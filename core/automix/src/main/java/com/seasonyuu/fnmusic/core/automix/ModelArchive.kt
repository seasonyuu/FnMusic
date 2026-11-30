package com.seasonyuu.fnmusic.core.automix

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** No untrusted size, entry name or response body can grow storage without a bound. */
internal object ModelArchive {
    fun download(input: InputStream, target: File, expectedBytes: Long, digest: String,
        checkCancelled: () -> Unit = {}, progress: (Long) -> Unit = {}) {
        val hash = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        try {
            target.outputStream().buffered().use { output ->
                val block = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled()
                    val n = input.read(block)
                    if (n < 0) break
                    bytes += n
                    check(bytes <= expectedBytes) { "模型下载超过固定包体大小" }
                    hash.update(block, 0, n)
                    output.write(block, 0, n)
                    progress(bytes)
                }
            }
            check(bytes == expectedBytes && hash.digest().hex() == digest) { "模型下载校验失败" }
        } catch (e: Throwable) { target.delete(); throw e }
    }

    fun extract(archive: File, destination: File, allowed: Set<String>, maximumBytes: Long,
        checkCancelled: () -> Unit = {}) {
        check(destination.mkdirs() || destination.isDirectory)
        var bytes = 0L
        val found = mutableSetOf<String>()
        try {
            ZipInputStream(archive.inputStream().buffered()).use { zip ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled()
                    val entry = zip.nextEntry ?: break
                    check(!entry.isDirectory && entry.name in allowed && found.add(entry.name)) { "模型包文件列表无效" }
                    check(entry.name == File(entry.name).name && !entry.name.contains('\\')) { "模型包路径无效" }
                    File(destination, entry.name).outputStream().buffered().use { output ->
                        while (true) {
                            checkCancelled()
                            val n = zip.read(buffer)
                            if (n < 0) break
                            bytes += n
                            check(bytes <= maximumBytes) { "模型解压大小超出限制" }
                            output.write(buffer, 0, n)
                        }
                    }
                }
            }
            check(found == allowed && allowed.all { File(destination, it).length() > 0 }) { "模型包不完整" }
        } catch (e: Throwable) { destination.deleteRecursively(); throw e }
    }

    fun digest(file: File): String = file.inputStream().buffered().use { input ->
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
        hash.digest().hex()
    }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
}
