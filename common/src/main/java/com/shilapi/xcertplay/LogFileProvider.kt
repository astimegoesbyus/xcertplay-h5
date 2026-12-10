package com.shilapi.xcertplay

import androidx.core.content.FileProvider

/**
 * Dedicated FileProvider for sharing the session log.
 *
 * A separate subclass (same pattern as DiPlay's DiagnosticReportProvider)
 * so the merged app manifest cannot broaden the exposed paths beyond
 * the logs directory declared in res/xml/log_file_paths.xml.
 */
class LogFileProvider : FileProvider()
