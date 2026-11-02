package dev.nickolaj.pocketnix.core

import android.webkit.MimeTypeMap

/** The MIME type Android maps [name]'s extension to, or `application/octet-stream`. */
fun mimeTypeOf(name: String): String = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
