/*
 * Native TUN setup for wired CarPlay, bypassing VpnService entirely.
 *
 * The HU's ROM never brings the VpnService consent/establish path up, but this
 * permissive ROM lets an app process open /dev/net/tun and configure the
 * interface with raw ioctls (CAP_NET_ADMIN is granted to the app uid — the same
 * capability the CAR_clone wired build relies on for its `ip` shell commands).
 *
 * One JNI entry point: create the TUN, assign the link-local IPv6 address,
 * set MTU, bring the interface up, wait out DAD, and hand the fd back to Java,
 * which wraps it with ParcelFileDescriptor.adoptFd(). The existing
 * Ipv6NcmBridge then pumps packets between this fd and the iPhone NCM link —
 * it never cared where the tun fd came from.
 */

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <net/if.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/types.h>
#include <unistd.h>

#include <android/log.h>

#define LOG_TAG "xcertplay-usb"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#define TUN_DEV_PATH "/dev/net/tun"
#define TUN_IFNAME_FMT "xctun%%d"
#define IPV6_PREFIX_LEN 64
/* /proc/net/if_inet6 flag bit: address still undergoing DAD. */
#define IF_INET6_TENTATIVE 0x10
#define DAD_WAIT_ROUNDS 30
#define DAD_WAIT_USEC 100000

static void throw_native_tun_error(JNIEnv *env, int error_number, const char *operation) {
    char message[192];
    snprintf(message, sizeof(message), "native TUN %s failed: errno=%d (%s)", operation,
             error_number, strerror(error_number));

    jclass exception_class =
            (*env)->FindClass(env, "com/shilapi/xcertplay/network/NativeTunException");
    if (exception_class == NULL) return;

    jmethodID constructor =
            (*env)->GetMethodID(env, exception_class, "<init>", "(Ljava/lang/String;)V");
    if (constructor == NULL) return;

    jstring detail = (*env)->NewStringUTF(env, message);
    if (detail == NULL) return;

    jobject exception = (*env)->NewObject(env, exception_class, constructor, detail);
    if (exception != NULL) (*env)->Throw(env, exception);
}

/* Render an in6_addr as the 32-char lowercase hex used in /proc/net/if_inet6. */
static void addr_to_proc_hex(const struct in6_addr *addr, char out[33]) {
    static const char hexdigits[] = "0123456789abcdef";
    for (int i = 0; i < 16; i++) {
        out[2 * i] = hexdigits[(addr->s6_addr[i] >> 4) & 0xf];
        out[2 * i + 1] = hexdigits[addr->s6_addr[i] & 0xf];
    }
    out[32] = '\0';
}

/*
 * Wait until our address on the new interface clears the tentative flag
 * (kernel DAD). Returns 0 when ready, 1 when the address stayed tentative
 * through the extended wait, 2 when it never appeared, or -errno when
 * /proc/net/if_inet6 could not be read. The caller treats anything but 0 as
 * a hard failure: a tentative or missing address cannot carry traffic, and
 * proceeding anyway only moves the failure somewhere harder to read.
 */
static int wait_for_dad(const char *ifname, const struct in6_addr *addr) {
    char want[33];
    addr_to_proc_hex(addr, want);

    int saw_tentative = 0;
    for (int round = 0; round < DAD_WAIT_ROUNDS * 2; round++) {
        FILE *f = fopen("/proc/net/if_inet6", "r");
        if (f == NULL) return -errno;
        char line[256];
        int found = 0;
        int tentative = 0;
        while (fgets(line, sizeof(line), f) != NULL) {
            char addr_hex[33];
            char name[IFNAMSIZ];
            unsigned int flags;
            if (sscanf(line, "%32s %*x %*x %*x %x %15s", addr_hex, &flags, name) != 3) continue;
            if (strcmp(name, ifname) != 0) continue;
            if (strcmp(addr_hex, want) != 0) continue;
            found = 1;
            tentative = (flags & IF_INET6_TENTATIVE) != 0;
            break;
        }
        fclose(f);
        if (found && !tentative) {
            ALOGI("[tun] DAD ready on %s after %d rounds", ifname, round + 1);
            return 0;
        }
        if (found && tentative) saw_tentative = 1;
        /* First window elapsed without the address ever appearing: it will
         * not show up in the second window either. */
        if (round + 1 == DAD_WAIT_ROUNDS && !saw_tentative) break;
        usleep(DAD_WAIT_USEC);
    }
    return saw_tentative ? 1 : 2;
}

/*
 * This ROM ships no /dev/net/tun node (open returns ENOENT — verified in-car
 * 2026-12-02), and CAR_clone's helper creates it on the fly
 * (`mkdir -p /dev/net && mknod <path> c 10 200 && chmod 600 <path>`). The app
 * uid can write /dev on this permissive ROM, so do the same in-process before
 * opening. A pre-existing path is NOT taken on faith: EEXIST only proves
 * something is there, so verify it is the right character device (c 10 200)
 * and rebuild it when it is not. Returns 0 when the node should be openable,
 * else the errno that stopped us (the caller still attempts the open, and
 * reports this errno separately from the open errno).
 */
static int ensure_tun_node(void) {
    if (mkdir("/dev/net", 0755) < 0) {
        if (errno != EEXIST) {
            ALOGW("[tun] mkdir /dev/net failed: errno=%d (%s)", errno, strerror(errno));
            return errno;
        }
        struct stat dir_st;
        if (stat("/dev/net", &dir_st) < 0 || !S_ISDIR(dir_st.st_mode)) {
            ALOGW("[tun] /dev/net exists but is not a directory");
            return ENOTDIR;
        }
    }

    struct stat st;
    if (lstat(TUN_DEV_PATH, &st) == 0) {
        if (S_ISCHR(st.st_mode) && major(st.st_rdev) == 10 && minor(st.st_rdev) == 200) {
            ALOGI("[tun] tun node %s already present (c 10 200)", TUN_DEV_PATH);
        } else {
            ALOGW("[tun] %s exists but is not c 10 200 (mode=%o rdev=%u:%u); rebuilding",
                  TUN_DEV_PATH, (unsigned)st.st_mode, (unsigned)major(st.st_rdev),
                  (unsigned)minor(st.st_rdev));
            if (unlink(TUN_DEV_PATH) < 0) {
                ALOGW("[tun] unlink %s failed: errno=%d (%s)", TUN_DEV_PATH, errno,
                      strerror(errno));
                return errno;
            }
            if (mknod(TUN_DEV_PATH, S_IFCHR | 0600, makedev(10, 200)) < 0) {
                ALOGW("[tun] mknod %s failed: errno=%d (%s)", TUN_DEV_PATH, errno,
                      strerror(errno));
                return errno;
            }
            ALOGI("[tun] tun node %s rebuilt (c 10 200)", TUN_DEV_PATH);
        }
    } else if (errno == ENOENT) {
        if (mknod(TUN_DEV_PATH, S_IFCHR | 0600, makedev(10, 200)) < 0) {
            ALOGW("[tun] mknod %s failed: errno=%d (%s)", TUN_DEV_PATH, errno, strerror(errno));
            return errno;
        }
        ALOGI("[tun] tun node %s created (c 10 200)", TUN_DEV_PATH);
    } else {
        ALOGW("[tun] lstat %s failed: errno=%d (%s)", TUN_DEV_PATH, errno, strerror(errno));
        return errno;
    }

    if (access(TUN_DEV_PATH, R_OK | W_OK) < 0) {
        ALOGW("[tun] access %s R/W failed: errno=%d (%s)", TUN_DEV_PATH, errno, strerror(errno));
        return errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_shilapi_xcertplay_network_NativeTun_nativeCreateTun(JNIEnv *env, jobject thiz,
                                                             jstring link_local,
                                                             jint mtu) {
    (void)thiz;

    const char *addr_str = (*env)->GetStringUTFChars(env, link_local, NULL);
    if (addr_str == NULL) return -1;

    struct in6_addr addr;
    if (inet_pton(AF_INET6, addr_str, &addr) != 1) {
        (*env)->ReleaseStringUTFChars(env, link_local, addr_str);
        throw_native_tun_error(env, EINVAL, "parse link-local address");
        return -1;
    }

    int node_err = ensure_tun_node();
    int tun_fd = open(TUN_DEV_PATH, O_RDWR);
    if (tun_fd < 0) {
        int err = errno;
        (*env)->ReleaseStringUTFChars(env, link_local, addr_str);
        char op[96];
        snprintf(op, sizeof(op), "open /dev/net/tun (node setup errno=%d)", node_err);
        throw_native_tun_error(env, err, op);
        return -1;
    }

    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    ifr.ifr_flags = IFF_TUN | IFF_NO_PI;
    snprintf(ifr.ifr_name, IFNAMSIZ, TUN_IFNAME_FMT);

    int rc = -1;
    int ctl = -1;

    if (ioctl(tun_fd, TUNSETIFF, &ifr) < 0) {
        throw_native_tun_error(env, errno, "[tun] TUNSETIFF");
        goto out;
    }
    /* ifr_name now holds the kernel-assigned interface name; keep our own copy. */
    char ifname[IFNAMSIZ];
    snprintf(ifname, sizeof(ifname), "%s", ifr.ifr_name);
    ALOGI("[tun] TUN device created: %s (fd=%d)", ifname, tun_fd);

    ctl = socket(AF_INET6, SOCK_DGRAM, 0);
    if (ctl < 0) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] socket(AF_INET6) for ioctls on %s", ifname);
        throw_native_tun_error(env, errno, op);
        goto out;
    }

    unsigned int ifindex = if_nametoindex(ifname);
    if (ifindex == 0) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] if_nametoindex %s", ifname);
        throw_native_tun_error(env, errno, op);
        goto out;
    }

    struct in6_ifreq ifr6;
    memset(&ifr6, 0, sizeof(ifr6));
    memcpy(&ifr6.ifr6_addr, &addr, sizeof(addr));
    ifr6.ifr6_ifindex = ifindex;
    ifr6.ifr6_prefixlen = IPV6_PREFIX_LEN;
    if (ioctl(ctl, SIOCSIFADDR, &ifr6) < 0) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] SIOCSIFADDR %s/%d on %s", addr_str, IPV6_PREFIX_LEN, ifname);
        throw_native_tun_error(env, errno, op);
        goto out;
    }
    ALOGI("[tun] address %s/%d assigned on %s", addr_str, IPV6_PREFIX_LEN, ifname);

    memset(&ifr, 0, sizeof(ifr));
    snprintf(ifr.ifr_name, IFNAMSIZ, "%s", ifname);
    ifr.ifr_mtu = mtu;
    if (ioctl(ctl, SIOCSIFMTU, &ifr) < 0) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] SIOCSIFMTU %d on %s", mtu, ifname);
        throw_native_tun_error(env, errno, op);
        goto out;
    }

    if (ioctl(ctl, SIOCGIFFLAGS, &ifr) < 0) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] SIOCGIFFLAGS on %s", ifname);
        throw_native_tun_error(env, errno, op);
        goto out;
    }
    /* Up + multicast. Deliberately no IFF_NOARP: Ipv6NcmBridge relies on the
     * kernel for link-local neighbor discovery on this interface. */
    ifr.ifr_flags |= IFF_UP | IFF_MULTICAST;
    if (ioctl(ctl, SIOCSIFFLAGS, &ifr) < 0) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] SIOCSIFFLAGS UP|MULTICAST on %s", ifname);
        throw_native_tun_error(env, errno, op);
        goto out;
    }

    ALOGI("[tun] TUN %s up: %s/%d mtu=%d", ifname, addr_str, IPV6_PREFIX_LEN, mtu);

    int dad = wait_for_dad(ifname, &addr);
    if (dad == 1) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] DAD tentative timeout on %s", ifname);
        throw_native_tun_error(env, ETIMEDOUT, op);
        goto out;
    }
    if (dad == 2) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] DAD address absent on %s", ifname);
        throw_native_tun_error(env, EADDRNOTAVAIL, op);
        goto out;
    }
    if (dad < 0) {
        char op[96];
        snprintf(op, sizeof(op), "[tun] DAD read /proc/net/if_inet6 for %s", ifname);
        throw_native_tun_error(env, -dad, op);
        goto out;
    }

    rc = tun_fd;
    tun_fd = -1; /* ownership moves to Java via adoptFd */

out:
    (*env)->ReleaseStringUTFChars(env, link_local, addr_str);
    if (ctl >= 0) close(ctl);
    if (tun_fd >= 0) close(tun_fd);
    return rc;
}
