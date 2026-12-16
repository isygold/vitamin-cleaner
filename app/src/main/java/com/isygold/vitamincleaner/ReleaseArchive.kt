package com.isygold.vitamincleaner

/**
 * Structural analysis of an archive that may be a VPK itself or a container
 * zip holding a VPK (and possibly the companion `_ftp` half).
 *
 * Everything here works on entry names only; it never extracts to paths.
 */
object ReleaseArchive {

    data class Item(val entry: ZipArchive.Entry, val path: String)

    data class Layout(
        /** The archive itself has eboot.bin, so it is treated as a VPK. */
        val direct: Boolean,
        /** Entry path of the VPK nested inside a container zip. */
        val nestedVpk: String?,
        /** Prefix of a sibling `*_ftp/` directory inside the container. */
        val ftpDirPrefix: String?,
        /** Entry path of a sibling `*_ftp.zip` inside the container. */
        val ftpZip: String?,
        /** Prefix of the VPK's folder when it also holds loose game data. */
        val looseDirPrefix: String?,
    )

    fun normalize(name: String): String = name.replace('\\', '/').trimStart('/')

    fun isJunk(name: String): Boolean {
        val n = normalize(name)
        if (n.isEmpty()) return true
        if (n.startsWith("__MACOSX/")) return true
        val base = n.substringAfterLast('/')
        return base == ".DS_Store" || base.equals("Thumbs.db", ignoreCase = true)
    }

    fun listItems(zip: ZipArchive): List<Item> {
        val out = ArrayList<Item>()
        for (entry in zip.entries) {
            if (entry.isDirectory) continue
            if (isJunk(entry.name)) continue
            out.add(Item(entry, normalize(entry.name)))
        }
        return out
    }

    fun analyze(paths: List<String>): Layout {
        if (paths.any { it.substringAfterLast('/').equals("eboot.bin", ignoreCase = true) }) {
            return Layout(true, null, null, null, null)
        }

        val vpks = paths.filter { it.lowercase().endsWith(".vpk") }
        val chosen = when {
            vpks.size == 1 -> vpks[0]
            vpks.size > 1 -> vpks.filter { it.lowercase().contains("install") }.singleOrNull()
            else -> null
        } ?: return Layout(false, null, null, null, null)

        val vpkDir = chosen.substringBeforeLast('/', "")
        val parentPrefix = if (vpkDir.isEmpty()) "" else "$vpkDir/"

        val ftpDir = findFtpDir(paths, chosen)
        val ftpZip = paths.firstOrNull { p ->
            val parent = p.substringBeforeLast('/', "")
            val base = p.substringAfterLast('/').lowercase()
            parent == vpkDir && base.endsWith(".zip") && base.contains("_ftp")
        }
        val loose = paths.any { p ->
            if (p == chosen) return@any false
            if (!p.startsWith(parentPrefix)) return@any false
            val rel = p.removePrefix(parentPrefix)
            rel.startsWith("sce_module/") || rel.startsWith("run/") || rel.startsWith("sce_sys/")
        }

        return Layout(
            direct = false,
            nestedVpk = chosen,
            ftpDirPrefix = ftpDir,
            ftpZip = ftpZip,
            looseDirPrefix = if (loose) parentPrefix else null,
        )
    }

    private fun findFtpDir(paths: List<String>, vpkPath: String): String? {
        val vpkDir = vpkPath.substringBeforeLast('/', "")
        val prefixes = LinkedHashSet<String>()
        for (p in paths) {
            if (p == vpkPath) continue
            val segs = p.split('/')
            for (i in 0 until segs.size - 1) {
                if (segs[i].lowercase().endsWith("_ftp")) {
                    prefixes.add(segs.subList(0, i + 1).joinToString("/") + "/")
                    break
                }
            }
        }
        return prefixes.firstOrNull { prefix ->
            prefix.removeSuffix("/").substringBeforeLast('/', "") == vpkDir
        } ?: prefixes.firstOrNull()
    }

    /** Files under [prefix], each paired with its path relative to that prefix. */
    fun entriesUnder(items: List<Item>, prefix: String): List<Pair<Item, String>> {
        val root = if (prefix.isEmpty() || prefix.endsWith("/")) prefix else "$prefix/"
        return items.mapNotNull { item ->
            if (!item.path.startsWith(root)) return@mapNotNull null
            val rel = item.path.removePrefix(root)
            if (rel.isEmpty()) return@mapNotNull null
            item to rel
        }
    }

    /**
     * Top-level folder to strip from a standalone companion zip, e.g.
     * `PCSF00034_ftp/run/...` -> `PCSF00034_ftp/`. Never strips actual game
     * root directories such as `run/` or `sce_module/`.
     */
    fun commonRootToStrip(paths: List<String>): String {
        if (paths.isEmpty()) return ""
        val tops = paths.map { it.substringBefore('/') }.distinct()
        if (tops.size != 1) return ""
        if (!paths.all { it.contains('/') }) return ""
        val top = tops[0]
        if (top.lowercase() in GAME_ROOTS) return ""
        return "$top/"
    }

    /**
     * Entries of a companion zip (a `*_ftp.zip` or a user-selected data zip),
     * normalized to VPK-relative paths. Refuses zips that look like a whole
     * release instead of a data folder.
     */
    fun companionEntries(zip: ZipArchive): List<Pair<Item, String>> {
        val items = listItems(zip)
        if (items.isEmpty()) throw CleanerException("the selected zip is empty")
        if (items.any {
                val base = it.path.substringAfterLast('/')
                base.equals("eboot.bin", ignoreCase = true) ||
                    it.path.lowercase().endsWith(".vpk")
            }
        ) {
            throw CleanerException(
                "the selected zip looks like a whole release, not a game-data folder"
            )
        }
        val root = commonRootToStrip(items.map { it.path })
        return entriesUnder(items, root)
    }

    private val GAME_ROOTS = setOf("run", "sce_module", "sce_sys")
}
