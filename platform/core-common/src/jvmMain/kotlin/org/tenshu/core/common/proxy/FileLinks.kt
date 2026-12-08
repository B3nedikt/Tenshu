package org.tenshu.core.common.proxy

import java.io.File

/**
 * Whether [file] is a link, which a recursive delete must remove and never descend into.
 *
 * ⚠ Per platform because the portable test fails on one each way: Android (API 24) has no
 * `java.nio.file`, and on Windows `File.canonicalFile` does not resolve links, so comparing
 * canonical paths finds none there and a delete would empty the link's target.
 */
internal expect fun isLinkOrReparsePoint(file: File): Boolean
