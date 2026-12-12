package com.lumalow.brightness

import java.util.concurrent.TimeUnit

/**
 * Runs inside a Shizuku UserService process with shell/root identity.
 * It intentionally exposes only a small command bridge to the app process.
 */
class ShizukuBacklightService : IShizukuBacklightService.Stub() {

    override fun execute(command: String): String {
        require(command.length <= 16_384) { "命令过长" }
        return try {
            val process = ProcessBuilder("sh")
                .redirectErrorStream(true)
                .start()
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(command)
                writer.write("\nexit\n")
                writer.flush()
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            if (!process.waitFor(12, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                "124\nShizuku 命令超时。"
            } else {
                "${process.exitValue()}\n$output"
            }
        } catch (e: Exception) {
            "127\n${e.message ?: e.javaClass.simpleName}"
        }
    }

    override fun destroy() {
        System.exit(0)
    }
}
