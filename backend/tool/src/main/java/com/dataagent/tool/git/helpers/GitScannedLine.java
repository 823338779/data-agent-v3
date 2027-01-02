package com.dataagent.tool.git.helpers;

import static com.dataagent.tool.git.helpers.GitText.excerpt;

record GitScannedLine(int lineNumber, String text, boolean prefixTruncated, String matchExcerpt) {
    String preview() { return excerpt(text, 0, 0); }
}
