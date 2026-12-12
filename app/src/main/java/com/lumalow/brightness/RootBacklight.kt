package com.lumalow.brightness

import java.io.File
import java.util.concurrent.TimeUnit

/** A small root bridge. All values and paths are validated before reaching the shell. */
object RootBacklight {
    data class Result(val exitCode: Int, val output: String) {
        val isSuccess: Boolean get() = exitCode == 0
    }

    data class Node(val path: String, val max: Int, val current: Int) {
        val percent: Int get() = if (max > 0) (current * 100 / max) else 0
    }

    private val safePath = Regex("[A-Za-z0-9_./-]+")

    @Synchronized
    fun execute(command: String, timeoutSeconds: Long = 15): Result {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                Result(124, "Root 命令超时。若这是首次授权，请先在弹出的 Root 管理器中允许，再重试。")
            } else {
                val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
                Result(process.exitValue(), output)
            }
        } catch (e: Exception) {
            Result(127, "无法执行 Root：${e.message ?: "未找到 su 命令"}")
        }
    }

    fun hasRoot(): Result = execute("id -u")

    fun quote(path: String): String {
        require(safePath.matches(path)) { "非法背光路径" }
        return "'${path.replace("'", "'\\''")}'"
    }

    internal val SCAN_SCRIPT = """
            for d in /sys/class/backlight/*; do
              [ -d "${'$'}d" ] || continue
              b="${'$'}d/brightness"; m="${'$'}d/max_brightness"
              [ -r "${'$'}b" ] && [ -r "${'$'}m" ] || continue
              max=$(cat "${'$'}m" 2>/dev/null)
              cur=$(cat "${'$'}b" 2>/dev/null)
              printf '%s|%s|%s\n' "${'$'}b" "${'$'}max" "${'$'}cur"
            done
            for b in /sys/class/leds/lcd-backlight/brightness /sys/class/leds/backlight/brightness; do
              [ -r "${'$'}b" ] || continue
              m="${'$'}{b%/*}/max_brightness"
              [ -r "${'$'}m" ] || continue
              max=$(cat "${'$'}m" 2>/dev/null)
              cur=$(cat "${'$'}b" 2>/dev/null)
              printf '%s|%s|%s\n' "${'$'}b" "${'$'}max" "${'$'}cur"
            done
        """.trimIndent()

    fun nodesFromResult(result: Result): List<Node> {
        if (!result.isSuccess) return emptyList()
        return result.output.lineSequence().mapNotNull { line ->
            val p = line.split("|")
            if (p.size != 3) return@mapNotNull null
            val max = p[1].toIntOrNull() ?: return@mapNotNull null
            val cur = p[2].toIntOrNull() ?: return@mapNotNull null
            if (p[0].matches(safePath) && max > 0 && cur >= 0) Node(p[0], max, cur) else null
        }.distinctBy { it.path }.sortedBy { it.path }.toList()
    }

    fun listTargets(): List<Node> = nodesFromResult(execute(SCAN_SCRIPT))

    fun listNodes(): Result {
        val nodes = listTargets()
        return if (nodes.isEmpty()) Result(1, "未发现可读的背光节点。")
        else Result(0, nodes.joinToString("\n") { "${it.path}|${it.max}|${it.current}" })
    }

    fun parseNodes(result: Result): List<Node> = nodesFromResult(result)

    fun read(path: String, max: Int): Result {
        val p = quote(path)
        return execute("cur=$(cat $p 2>/dev/null) || exit 1; printf '%s' \"\$cur\"")
    }

    /** Writes a native backlight value and verifies it by reading the node back. */
    fun write(path: String, max: Int, value: Int): Result {
        require(value in 0..max) { "亮度超出节点范围" }
        val p = quote(path)
        return execute("printf '%s\\n' $value > $p || exit 1; cur=$(cat $p 2>/dev/null) || exit 2; printf '%s' \"\$cur\"")
    }

    fun displayName(node: Node): String {
        val tail = File(node.path).parentFile?.name ?: "backlight"
        return "$tail · ${node.max} 级"
    }
}
