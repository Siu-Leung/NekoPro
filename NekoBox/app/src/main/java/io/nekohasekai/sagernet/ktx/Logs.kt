package io.nekohasekai.sagernet.ktx

import libcore.Libcore
import java.io.InputStream
import java.io.OutputStream

object Logs {

    private fun mkTag(): String {
        val stackTrace = Thread.currentThread().stackTrace
        return stackTrace[4].className.substringAfterLast(".")
    }

    private fun printlnNative(line: String) {
        try {
            Libcore.nekoLogPrintln(line)
        } catch (_: UnsatisfiedLinkError) {
            System.err.println(line)
        } catch (_: NoClassDefFoundError) {
            System.err.println(line)
        }
    }

    // level int use logrus.go

    fun d(message: String) {
        printlnNative("[Debug] [${mkTag()}] $message")
    }

    fun d(message: String, exception: Throwable) {
        printlnNative("[Debug] [${mkTag()}] $message" + "\n" + exception.stackTraceToString())
    }

    fun i(message: String) {
        printlnNative("[Info] [${mkTag()}] $message")
    }

    fun i(message: String, exception: Throwable) {
        printlnNative("[Info] [${mkTag()}] $message" + "\n" + exception.stackTraceToString())
    }

    fun w(message: String) {
        printlnNative("[Warning] [${mkTag()}] $message")
    }

    fun w(message: String, exception: Throwable) {
        printlnNative("[Warning] [${mkTag()}] $message" + "\n" + exception.stackTraceToString())
    }

    fun w(exception: Throwable) {
        printlnNative("[Warning] [${mkTag()}] " + exception.stackTraceToString())
    }

    fun e(message: String) {
        printlnNative("[Error] [${mkTag()}] $message")
    }

    fun e(message: String, exception: Throwable) {
        printlnNative("[Error] [${mkTag()}] $message" + "\n" + exception.stackTraceToString())
    }

    fun e(exception: Throwable) {
        printlnNative("[Error] [${mkTag()}] " + exception.stackTraceToString())
    }

}

fun InputStream.use(out: OutputStream) {
    use { input ->
        out.use { output ->
            input.copyTo(output)
        }
    }
}