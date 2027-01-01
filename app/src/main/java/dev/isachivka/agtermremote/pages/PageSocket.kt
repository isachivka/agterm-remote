package dev.isachivka.agtermremote.pages

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/** One connection to the server of a page that lives on the Mac's own loopback: bytes both ways. */
interface PageSocket : Closeable {
    val input: InputStream
    val output: OutputStream
}
