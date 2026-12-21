package io.github.bluntvoice.androidgamepad

/** A single user gesture may change only this app's entry. No saved whole-list rollback. */
internal class ServiceSelection(
    private val read: () -> String,
    private val write: (String) -> Unit,
) {
    private val pkg = BuildConfig.APPLICATION_ID
    private val component = "$pkg/$pkg.ControllerService"

    private fun ours(entry: String) = entry == component || entry == "$pkg/.ControllerService"

    private fun entries(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        val parts = raw.split(':')
        check(parts.all { it.matches(COMPONENT) }) { "无障碍列表格式异常，未继续操作" }
        return parts
    }

    private fun update(expected: String, next: String) {
        // Android stores all services under one key. Re-read immediately before each mutation.
        check(read() == expected) { "无障碍列表发生变化，已停止操作" }
        write(next)
        check(read() == next) { "系统未确认无障碍设置，请在系统设置中检查" }
    }

    fun recover(rebind: Boolean, waitForUnbind: () -> Unit) {
        val initial = read()
        val list = entries(initial)
        val others = list.filterNot(::ours)
        if (list.size == others.size) {
            update(initial, (list + component).joinToString(":"))
            return
        }
        if (!rebind) return
        val without = others.joinToString(":")
        update(initial, without)
        waitForUnbind()
        // Do not overwrite any intervening changes made by the system or another app.
        update(without, initial)
    }

    private companion object {
        val COMPONENT = Regex("""[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+""")
    }
}
