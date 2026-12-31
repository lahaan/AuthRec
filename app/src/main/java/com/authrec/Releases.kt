package com.authrec

/**
 * AuthRec's releases on GitHub as [Updates] needs them, and which of them are worth offering over
 * the installed version. Nothing of Android in here: `tools/evosim/run.sh update` checks it on a desk.
 */
internal object Releases {
    /** [sha256]: GitHub's own digest of the APK, or null where it gives none. */
    class Release(val tag: String, val preRelease: Boolean, val date: String, val notes: String, val page: String,
                  val apkUrl: String, val apkBytes: Long, val sha256: String?) {
        val name get() = tag.removePrefix("v")
    }

    /**
     * Below 0: [a] is the older one. The numbers decide first ("1.0.10" is newer than "1.0.9", a
     * missing one is 0); at the same numbers a plain version is newer than its "-pre", and "-pre2"
     * newer than "-pre".
     */
    fun compare(a: String, b: String): Int {
        val x = numbers(a)
        val y = numbers(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return stage(a).compareTo(stage(b))
    }

    private fun numbers(v: String) = v.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }

    private fun stage(v: String): Int {
        val suffix = v.trim().substringAfter('-', "")
        return if (suffix.isEmpty()) Int.MAX_VALUE else suffix.filter { it.isDigit() }.take(6).toIntOrNull() ?: 1
    }

    /**
     * What to offer over [installed]: the newest full release and the newest pre-release, each only
     * if it is newer (and the pre-release only if it is newer than that full one too). Full first.
     */
    fun offers(all: List<Release>, installed: String): List<Release> {
        val newer = all.filter { compare(it.tag, installed) > 0 }
        val order = Comparator<Release> { a, b -> compare(a.tag, b.tag) }
        val full = newer.filter { !it.preRelease }.maxWithOrNull(order)
        val pre = newer.filter { it.preRelease }.maxWithOrNull(order)?.takeIf { full == null || compare(it.tag, full.tag) > 0 }
        return listOfNotNull(full, pre)
    }

    /** Release notes without their Markdown, and without the paragraph on installing by hand. */
    fun plainNotes(markdown: String): String = markdown.replace("\r", "").split(Regex("\n\\s*\n"))
        .filterNot { it.trimStart().startsWith("**Install") }
        .joinToString("\n\n") { paragraph ->
            paragraph.lines().joinToString("\n") { line ->
                line.replace(Regex("!\\[[^]]*]\\([^)]*\\)"), "")
                    .replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
                    .replace(Regex("^#{1,6}\\s+"), "")
                    .replace(Regex("^(\\s*)[-*]\\s+"), "$1• ")
                    .replace("**", "").replace("`", "")
                    .replace(Regex("(?<![\\w*])\\*([^*]+)\\*(?![\\w*])"), "$1")
            }
        }.trim()
}
