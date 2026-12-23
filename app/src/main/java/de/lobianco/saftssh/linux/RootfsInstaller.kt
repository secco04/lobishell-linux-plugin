package de.lobianco.saftssh.linux

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import de.lobianco.saftssh.linux.data.logging.AppLog
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Per-userland proot-based Ubuntu/Debian rootfs manager.
 *
 * Each "userland" is keyed by an id (the main app passes the connection id) so every connection can
 * have its OWN isolated rootfs. The big rootfs download is fetched once into the shared cache and
 * then extracted into each userland; proot's shared libs live once under `usr/lib`.
 *
 * ## Layout
 * ```
 * filesDir/
 *   userlands/<id>/
 *     rootfs/            ← the guest root  (rootfsDir)
 *       bin/bash         ← install sentinel
 *       .lobishell_arch  ← arch marker
 *     tmp/               ← proot --bind /tmp
 *   usr/lib/             ← proot's libtalloc / libandroid-shmem (shared)
 * cacheDir/rootfs-<arch>.tar.gz  ← shared download, reused for new userlands
 * ```
 */
object RootfsInstaller {

    private const val TAG = "RootfsInstaller"

    /**
     * Ubuntu Base 24.04.4 (Noble) — official, stable, working `apt`. `<ARCH>` → Ubuntu arch token
     * (arm64 / amd64 / armhf) via [ubuntuArch]. Note: 24.04 has no i386 build.
     */
    private const val ROOTFS_URL: String =
        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.4-base-<ARCH>.tar.gz"

    /** SHA-256 of the tarballs behind [ROOTFS_URL], from the SHA256SUMS file next to them. Must be
     *  updated together with the URL — a tarball that doesn't match is deleted and refused. */
    private val ROOTFS_SHA256: Map<String, String> = mapOf(
        "amd64" to "c1e67ef7b17a6300e136118bd1dc04725009cb376c1aad10abcf8cd453628d58",
        "arm64" to "04207713ece899c3740823d33690441ad3a7f0ded1101aca744e2b0f37ac7ff2",
        "armhf" to "991520b47f6586f38a78505cf016e300b6191bb8ff86a0723481ec23a37ab7f4",
    )

    // ── File modes ──────────────────────────────────────────────────────────
    // This app runs with Android's umask 077, so anything it creates is private to its own uid
    // unless the mode is set explicitly. Under proot that never shows (every guest process IS that
    // uid), but in a root chroot it does: the whole tree is owned by this app's uid, and any root
    // process that drops its capabilities (ping, apt's sandbox, Chromium's child processes) then
    // can't even traverse a 0700 / or /usr — "cannot open shared object file: Permission denied".
    private val MODE_MASK = "7777".toInt(8)   // permissions + setuid/setgid/sticky
    private val PERM_MASK = "777".toInt(8)
    private val OWNER_RW = "600".toInt(8)
    private val OWNER_RWX = "700".toInt(8)
    private val MODE_644 = "644".toInt(8)
    private val MODE_755 = "755".toInt(8)
    private val MODE_1777 = "1777".toInt(8)
    private val OTHER_RWX = "7".toInt(8)

    /** Present once the rootfs' modes are right: written after a (fixed) extraction, or after
     *  [repairLegacyModes] fixed a rootfs extracted by an older version of this plugin. */
    private const val MODES_MARKER = ".lobishell_modes_v1"

    /** Android (CONFIG_ANDROID_PARANOID_NETWORK) only lets members of gid 3003 (inet) open network
     *  sockets, and 3004 (net_raw) raw ones — or holders of CAP_NET_RAW. Real root has that, but a
     *  root process that drops its capabilities loses the network entirely: `ping host` failed with
     *  "Temporary failure in name resolution" (it resolves after dropping them). Each entry: gid,
     *  the name used if the group doesn't exist yet, and the users made members of it. */
    private val NETWORK_GROUPS: List<Triple<Int, String, List<String>>> = listOf(
        Triple(3003, "aid_3003", listOf("root", "_apt")),
        Triple(3004, "aid_3004", listOf("root")),
    )

    // ── Paths ───────────────────────────────────────────────────────────────

    private fun userlandsRoot(context: Context): File = File(context.filesDir, "userlands")

    /** Sanitize an id into a safe single directory name. */
    private fun safeId(id: String): String {
        val s = id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        return s.ifBlank { "default" }
    }

    fun userlandDir(context: Context, id: String): File = File(userlandsRoot(context), safeId(id))
    fun rootfsDir(context: Context, id: String): File = File(userlandDir(context, id), "rootfs")
    fun tmpDir(context: Context, id: String): File = File(userlandDir(context, id), "tmp")

    /** [tmpDir], created if needed and world-writable + sticky like a real /tmp (it's bound over the
     *  guest's /tmp in both modes). Created under the app's 077 umask it was 0700, which in a root
     *  chroot shuts every other user — and every root process without capabilities — out of /tmp.
     *  It's only reachable through this app's private data dir, so 1777 opens nothing outside. */
    fun ensureTmpDir(context: Context, id: String): File =
        tmpDir(context, id).apply { mkdirs(); chmodQuietly(this, MODE_1777) }
    private fun archMarker(context: Context, id: String): File = File(rootfsDir(context, id), ".lobishell_arch")

    // ── State ───────────────────────────────────────────────────────────────

    /** True once this userland's rootfs is installed (matching the current ABI). */
    fun isInstalled(context: Context, id: String): Boolean =
        File(rootfsDir(context, id), "bin/bash").exists() &&
            runCatching { archMarker(context, id).readText().trim() == arch() }.getOrDefault(false)

    /** Ids of all installed userlands (subdirs of `userlands/` with a usable rootfs). */
    fun listUserlandIds(context: Context): List<String> =
        userlandsRoot(context).listFiles()
            ?.filter { it.isDirectory && File(it, "rootfs/bin/bash").exists() }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    /** Total bytes used by one userland (rootfs + tmp). */
    fun userlandSize(context: Context, id: String): Long = dirSize(userlandDir(context, id))

    /** Delete one userland entirely. Returns bytes freed. */
    fun clear(context: Context, id: String): Long {
        val dir = userlandDir(context, id)
        val freed = dirSize(dir)
        // Root-chroot mode leaves /dev|/sys|/proc|/tmp bind-mounted under rootfs in the host mount
        // table (no mount namespace — see RootContainerSupport). deleteRecursively() would fail on
        // those busy mountpoints, so unmount them first. mountsClear is a SAFETY gate on the root
        // `rm -rf` below: only escalate to it once we've verified nothing is still mounted under
        // rootfs, otherwise a root rm could cross a live /dev bind into the host. No-op / clear on
        // the standard (proot) flavor, where nothing is ever mounted there.
        val mountsClear = if (BuildConfig.SUPPORTS_ROOT_CONTAINERS)
            RootContainerSupport.unmountSubmountsBlocking(rootfsDir(context, id).absolutePath)
        else true
        runCatching { dir.deleteRecursively() }
        if (dir.exists() && BuildConfig.SUPPORTS_ROOT_CONTAINERS && mountsClear) {
            RootContainerSupport.forceRemoveBlocking(dir.absolutePath)
        }
        AppLog.i(TAG, "Cleared userland '$id' — freed $freed bytes")
        return freed
    }

    private fun dirSize(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        // Root-chroot sessions bind-mount /dev|/sys|/proc|/tmp under rootfs and DON'T clean them up
        // until the userland is deleted, so a size walk done while a session has run would descend
        // into the still-mounted /proc — where virtual files like /proc/kcore report a fake length
        // equal to the machine's whole memory (multiple GB), wildly inflating the reported size.
        // Refuse to cross filesystem boundaries (mountpoints have a different st_dev than the top
        // dir): that skips every bind mount and virtual fs, counting only the real rootfs files.
        val topDev = runCatching { Os.lstat(f.absolutePath).st_dev }.getOrNull()
        return f.walkTopDown()
            .onEnter { dir ->
                topDev == null ||
                    runCatching { Os.lstat(dir.absolutePath).st_dev }.getOrDefault(topDev) == topDev
            }
            .filter { it.isFile }
            .sumOf { it.length() }
    }

    fun arch(): String = when (Build.SUPPORTED_ABIS.firstOrNull()) {
        "arm64-v8a"   -> "aarch64"
        "armeabi-v7a" -> "arm"
        "x86_64"      -> "x86_64"
        "x86"         -> "i686"
        else          -> "aarch64"
    }

    private fun ubuntuArch(): String = when (arch()) {
        "aarch64" -> "arm64"
        "arm"     -> "armhf"
        "x86_64"  -> "amd64"
        "i686"    -> "i386"
        else      -> "amd64"
    }

    // ── Install ─────────────────────────────────────────────────────────────

    /**
     * Install this userland's rootfs (blocking — call from a binder/worker thread). The rootfs
     * download is fetched once into the shared cache and reused for every userland.
     */
    fun install(context: Context, id: String, progress: (String) -> Unit = {}): Result<Unit> = runCatching {
        if (isInstalled(context, id)) {
            AppLog.i(TAG, "Userland '$id' already installed — skipping")
            return@runCatching
        }
        AppLog.i(TAG, "Installing userland '$id' (arch=${arch()})")
        progress("Setting up Linux userland (${ubuntuArch()})…")

        extractRootfs(context, id, progress)
        progress("Installing proot dependencies…")
        installProotLibs(context)
        ensureTmpDir(context, id)
        File(rootfsDir(context, id), MODES_MARKER).writeText("1\n")   // extracted with the tar's modes
        archMarker(context, id).writeText(arch())

        AppLog.i(TAG, "Userland '$id' ready: ${rootfsDir(context, id).absolutePath}")
        progress("Userland ready.")
    }.onFailure {
        AppLog.e(TAG, "Install failed for '$id': ${it.message}", it)
        progress("Install failed: ${it.message}")
    }

    /**
     * Write DNS + apt sources + group ids into this userland's rootfs so networking/apt work under
     * proot. Cheap & idempotent — call on every launch (fixes existing installs).
     */
    fun configureRootfs(context: Context, id: String) {
        val rootfs = rootfsDir(context, id)
        if (!rootfs.exists()) return
        // A rootfs extracted by an older version of this plugin has every directory at 0700.
        runCatching { repairLegacyModes(rootfs) }
            .onFailure { AppLog.w(TAG, "repairLegacyModes('$id') failed: ${it.message}") }
        runCatching {
            // Everything written below must be readable by every user in the guest (0644 / 0755):
            // created under the app's 077 umask it was 0600, and in a root chroot e.g. a 0600
            // resolv.conf left every process but full-capability root without name resolution.
            mkdirsPublic(File(rootfs, "etc"))
            // proot has no resolver; delete first because /etc/resolv.conf is often a dangling symlink.
            File(rootfs, "etc/resolv.conf").apply { delete(); writePublic(this, "nameserver 8.8.8.8\nnameserver 1.1.1.1\n") }
            File(rootfs, "etc/hosts").apply { delete(); writePublic(this, "127.0.0.1 localhost\n::1 localhost\n") }

            // Full Ubuntu Noble sources for the right arch (amd64/i386 → archive; others → ports).
            val u = ubuntuArch()
            val ports = u != "amd64" && u != "i386"
            val main = if (ports) "http://ports.ubuntu.com/ubuntu-ports" else "http://archive.ubuntu.com/ubuntu"
            val sec  = if (ports) "http://ports.ubuntu.com/ubuntu-ports" else "http://security.ubuntu.com/ubuntu"
            mkdirsPublic(File(rootfs, "etc/apt"))
            writePublic(File(rootfs, "etc/apt/sources.list"),
                "deb $main noble main restricted universe multiverse\n" +
                "deb $main noble-updates main restricted universe multiverse\n" +
                "deb $sec noble-security main restricted universe multiverse\n"
            )
            File(rootfs, "etc/apt/sources.list.d/ubuntu.sources").delete()

            // Disable apt's download sandbox. apt normally drops to the unprivileged `_apt` user to
            // fetch packages, but inside our chroot/proot on Android's app-private data partition
            // `_apt` can't traverse into the partial-download dir → the noisy "Download is performed
            // unsandboxed as root ... could not be accessed by user '_apt' (13: Permission denied)"
            // warning (apt then falls back to downloading as root anyway). Telling apt to just use
            // root for the sandbox user is the standard fix for chroot/container rootfs (proot-distro
            // does the same). Idempotent — rewritten every launch alongside the sources above.
            mkdirsPublic(File(rootfs, "etc/apt/apt.conf.d"))
            writePublic(File(rootfs, "etc/apt/apt.conf.d/99lobishell-nosandbox"),
                "APT::Sandbox::User \"root\";\n"
            )

            // /etc/group may belong to real root by now (groupadd/usermod in a root chroot write a
            // new file), which this app can't write — that must not cost the rest of the setup.
            runCatching {
                // Silence "groups: cannot find name for group ID …" by adding the app's process GIDs.
                val gids = linkedSetOf(Os.getgid(), Os.getuid())
                runCatching {
                    File("/proc/self/status").readLines()
                        .firstOrNull { it.startsWith("Groups:") }
                        ?.removePrefix("Groups:")?.trim()
                        ?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }
                        ?.let { gids += it }
                }
                val groupFile = File(rootfs, "etc/group")
                val created = !groupFile.exists()
                val existing = groupFile.takeIf { it.exists() }?.readText() ?: ""
                val add = gids.filter { !existing.contains(":x:$it:") }
                    .joinToString("") { "aid_$it:x:$it:\n" }
                if (add.isNotEmpty()) groupFile.appendText(add)
                withNetworkGroups(groupFile.readText(), guestUsers(rootfs))?.let { groupFile.writeText(it) }
                if (created) chmodQuietly(groupFile, MODE_644)
            }.onFailure { AppLog.w(TAG, "configureRootfs('$id'): /etc/group not updated: ${it.message}") }

            // Bash only flushes history to $HISTFILE on a CLEAN exit. Users normally just close the
            // app/tab, which SIGKILLs the shell (LinuxSessionService.destroy()) before that ever runs
            // — history is silently lost. Force a flush after every command instead. The minimal
            // ubuntu-base rootfs ships no ~/.bashrc/~/.profile for root, but /etc/profile (from
            // base-files) always sources /etc/profile.d/*.sh, so that's the reliable anchor point.
            mkdirsPublic(File(rootfs, "etc/profile.d"))
            writePublic(File(rootfs, "etc/profile.d/00-lobishell-history.sh"),
                "export HISTFILE=\"\${HOME:-/root}/.bash_history\"\n" +
                "export HISTSIZE=10000\n" +
                "export HISTFILESIZE=20000\n" +
                "export HISTCONTROL=ignoredups\n" +
                "shopt -s histappend\n" +
                "export PROMPT_COMMAND=\"history -a\${PROMPT_COMMAND:+; \$PROMPT_COMMAND}\"\n"
            )
        }.onFailure { AppLog.w(TAG, "configureRootfs('$id') failed: ${it.message}") }
    }

    // ── Rootfs extraction ───────────────────────────────────────────────────

    private fun extractRootfs(context: Context, id: String, progress: (String) -> Unit) {
        val rootfs = rootfsDir(context, id)
        val staging = File(userlandDir(context, id), "rootfs-staging")
        staging.deleteRecursively()
        staging.mkdirs()

        // Directory modes are applied after extraction: mkdirs() creates them 0700 (app umask), and
        // parents get created implicitly before their own tar entry comes along.
        val dirModes = HashMap<File, Int>()
        dirModes[staging] = MODE_755   // the guest's / ("./" in the tar, which may be missing)

        progress("Extracting rootfs…")
        openTarballStream(context, progress).buffered().use { buffered ->
            // Detect compression by magic bytes: xz = FD 37 7A; gzip = 1F 8B.
            buffered.mark(16)
            val magic = ByteArray(6)
            val n = buffered.read(magic)
            buffered.reset()
            val decompressed: InputStream = when {
                n >= 3 && magic[0] == 0xFD.toByte() && magic[1] == 0x37.toByte() && magic[2] == 0x7A.toByte() ->
                    XZInputStream(buffered)
                n >= 2 && magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte() ->
                    GzipCompressorInputStream(buffered)
                else -> { AppLog.w(TAG, "Unrecognized compression magic — treating as raw tar"); buffered }
            }
            decompressed.use { ds ->
                TarArchiveInputStream(ds).use { tar ->
                    var entry = tar.nextEntry
                    while (entry != null) {
                        val name = entry.name.removePrefix("./").removePrefix("/")
                        if (name.isEmpty()) {
                            if (entry.isDirectory) dirModes[staging] = entry.mode
                            entry = tar.nextEntry; continue
                        }
                        val target = safeChild(staging, name)
                        when {
                            entry.isDirectory -> { target.mkdirs(); dirModes[target] = entry.mode }
                            entry.isSymbolicLink -> {
                                target.parentFile?.mkdirs()
                                runCatching {
                                    if (target.exists() || isSymlink(target)) target.delete()
                                    Os.symlink(entry.linkName, target.absolutePath)
                                }.onFailure { AppLog.w(TAG, "symlink ${target.path} -> ${entry.linkName}: ${it.message}") }
                            }
                            entry.isLink -> {
                                target.parentFile?.mkdirs()
                                val src = safeChild(staging, entry.linkName.removePrefix("./").removePrefix("/"))
                                if (src.exists()) {
                                    src.copyTo(target, overwrite = true)
                                    applyMode(target, entry.mode)
                                } else AppLog.w(TAG, "Hard link source missing: ${entry.linkName} — skipping $name")
                            }
                            else -> {
                                target.parentFile?.mkdirs()
                                target.outputStream().use { tar.copyTo(it) }
                                applyMode(target, entry.mode)
                            }
                        }
                        entry = tar.nextEntry
                    }
                }
            }
        }
        // Owner rwx is kept on every directory: this app owns the whole tree and must always be
        // able to write into it and delete it (proot runs every guest process as this uid).
        val failed = dirModes.count { (dir, mode) -> !chmodQuietly(dir, (mode and MODE_MASK) or OWNER_RWX) }
        if (failed > 0) AppLog.w(TAG, "Could not set the mode of $failed of ${dirModes.size} directories")

        // Same reason as clear(): a prior root-chroot session may have left bind mounts under the
        // old rootfs, which would make deleteRecursively() (and thus the rename below) fail with
        // "could not move staging". Unmount everything under it first, then delete — escalating to
        // a root `rm -rf` ONLY if that unmount verified the tree is mount-free (mountsClear), so a
        // root rm can never cross a live /dev bind into the host. All no-ops on the standard proot
        // flavor. Only after rootfs is truly gone can staging be renamed into its place.
        val mountsClear = if (BuildConfig.SUPPORTS_ROOT_CONTAINERS && rootfs.exists())
            RootContainerSupport.unmountSubmountsBlocking(rootfs.absolutePath)
        else true
        if (rootfs.exists()) rootfs.deleteRecursively()
        if (rootfs.exists() && BuildConfig.SUPPORTS_ROOT_CONTAINERS && mountsClear) {
            RootContainerSupport.forceRemoveBlocking(rootfs.absolutePath)
        }
        if (!staging.renameTo(rootfs)) error("Could not move staging → ${rootfs.absolutePath}")
        AppLog.i(TAG, "Rootfs extracted to ${rootfs.absolutePath}")
    }

    /** Tarball stream: bundled asset if present, else the shared cached download (fetched once). */
    private fun openTarballStream(context: Context, progress: (String) -> Unit): InputStream {
        val a = arch()
        tryOpenAsset(context, "rootfs-$a.tar.xz")?.let { return it.first }
        val cached = File(context.cacheDir, "rootfs-$a.tar.gz")
        // Checked here too: a download cut off half-way (app closed) leaves a truncated file behind.
        val cachedOk = cached.exists() && cached.length() > 0L &&
            runCatching { verifyChecksum(cached, ubuntuArch(), ROOTFS_SHA256, "rootfs") }.isSuccess
        if (cachedOk) {
            progress("Using cached rootfs (${"%.1f".format(cached.length() / 1_048_576.0)} MB)…")
        } else {
            downloadFile(ROOTFS_URL, cached, ubuntuArch(), "rootfs", ROOTFS_SHA256, progress)
        }
        return cached.inputStream()
    }

    private fun installProotLibs(context: Context) {
        val a = arch()
        val libDir = File(context.filesDir, "usr/lib").apply { mkdirs() }
        for (lib in listOf("libtalloc.so.2", "libandroid-shmem.so")) {
            if (File(libDir, lib).exists()) continue   // shared — install once
            val res = tryOpenAsset(context, "$lib-$a") ?: run { AppLog.w(TAG, "Missing lib asset $lib-$a"); continue }
            val dest = File(libDir, lib)
            res.first.use { it.copyTo(dest.outputStream()) }
            dest.setReadable(true, false)
            AppLog.i(TAG, "proot dependency installed: ${dest.absolutePath}")
        }
    }

    // ── Download / verify / utils ───────────────────────────────────────────

    private fun downloadFile(
        urlTemplate: String, destFile: File, arch: String, label: String,
        sha256Map: Map<String, String>, progress: (String) -> Unit = {},
    ): File {
        require(urlTemplate.isNotBlank()) { "No bundled $label asset and no URL configured" }
        val firstUrl = urlTemplate.replace("<ARCH>", arch)
        destFile.delete()
        var target = firstUrl
        var redirects = 0
        while (true) {
            val conn = (URL(target).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 120_000
                setRequestProperty("User-Agent", "lobishell-linux-plugin")
            }
            try {
                when (val code = conn.responseCode) {
                    in 300..399 -> {
                        val loc = conn.getHeaderField("Location") ?: error("Redirect $code without Location")
                        if (++redirects > 5) error("Too many redirects for $label")
                        target = URL(URL(target), loc).toString()
                    }
                    200 -> {
                        val total = conn.contentLengthLong
                        val totalMb = if (total > 0) "%.1f".format(total / 1_048_576.0) else "?"
                        progress("Downloading $label ($arch) from ${URL(target).host} — $totalMb MB")
                        conn.inputStream.use { input ->
                            destFile.outputStream().use { out ->
                                val buf = ByteArray(1 shl 16)
                                var done = 0L; var lastPct = -1
                                while (true) {
                                    val n = input.read(buf); if (n < 0) break
                                    out.write(buf, 0, n); done += n
                                    if (total > 0) {
                                        val pct = (done * 100 / total).toInt()
                                        if (pct >= lastPct + 5) {
                                            lastPct = pct
                                            progress("  $label: $pct%  (${"%.1f".format(done / 1_048_576.0)} / $totalMb MB)")
                                        }
                                    }
                                }
                            }
                        }
                        verifyChecksum(destFile, arch, sha256Map, label)
                        return destFile
                    }
                    else -> error("Download of $label failed HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun verifyChecksum(file: File, arch: String, sha256Map: Map<String, String>, label: String) {
        val expected = sha256Map[arch]?.lowercase() ?: return
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        if (actual != expected) { file.delete(); error("$label SHA-256 mismatch") }
    }

    private fun safeChild(base: File, name: String): File {
        val child = File(base, name)
        val basePath = base.canonicalPath
        val childPath = child.canonicalPath
        if (childPath != basePath && !childPath.startsWith(basePath + File.separator)) {
            error("Refusing tar entry that escapes staging dir: $name")
        }
        return child
    }

    /** The tar entry's own mode, so what Ubuntu keeps private stays private (/etc/shadow is 0640 —
     *  this used to make every file world-readable). Owner rw is kept: this app owns the tree and
     *  must always be able to update and delete it. setuid/setgid are dropped if refused. */
    private fun applyMode(file: File, mode: Int) {
        val wanted = (mode and MODE_MASK) or OWNER_RW
        if (!chmodQuietly(file, wanted)) chmodQuietly(file, wanted and PERM_MASK)
    }

    private fun chmodQuietly(file: File, mode: Int): Boolean =
        runCatching { Os.chmod(file.absolutePath, mode) }.isSuccess

    /** Writes [text] and makes the file 0644 — see the note in [configureRootfs]. */
    private fun writePublic(file: File, text: String) {
        file.writeText(text)
        chmodQuietly(file, MODE_644)
    }

    /** mkdirs(), but every directory it creates gets 0755 instead of the app umask's 0700. */
    private fun mkdirsPublic(dir: File) {
        val missing = generateSequence(dir) { it.parentFile }.takeWhile { !it.exists() }.toList()
        for (d in missing.asReversed()) {
            d.mkdir()
            chmodQuietly(d, MODE_755)
        }
    }

    /** Usernames in the guest's /etc/passwd (root if it can't be read). */
    private fun guestUsers(rootfs: File): Set<String> =
        runCatching { File(rootfs, "etc/passwd").readLines().map { it.substringBefore(':') }.toSet() }
            .getOrDefault(setOf("root"))

    /**
     * [groupText] (an /etc/group) with the [NETWORK_GROUPS] present and their users as members, or
     * null if nothing had to change. Membership in /etc/group is what logins pick up (sshd, su,
     * login — via initgroups); the root-chroot shell itself gets the groups from setpriv
     * ([RootContainerSupport.buildRootChrootScript]).
     */
    internal fun withNetworkGroups(groupText: String, users: Set<String>): String? {
        val lines = groupText.lines().filter { it.isNotEmpty() }.toMutableList()
        var changed = false
        for ((gid, defaultName, members) in NETWORK_GROUPS) {
            val wanted = members.filter { it in users }
            val i = lines.indexOfFirst { it.split(':').getOrNull(2) == gid.toString() }
            if (i < 0) {
                lines += "$defaultName:x:$gid:${wanted.joinToString(",")}"
                changed = true
                continue
            }
            val parts = lines[i].split(':').toMutableList()
            while (parts.size < 4) parts += ""
            val current = parts[3].split(',').filter { it.isNotBlank() }
            val missing = wanted.filter { it !in current }
            if (missing.isEmpty()) continue
            parts[3] = (current + missing).joinToString(",")
            lines[i] = parts.joinToString(":")
            changed = true
        }
        return if (changed) lines.joinToString("\n", postfix = "\n") else null
    }

    /**
     * One-time repair of a rootfs extracted by an older version of this plugin, which created
     * every directory 0700 (app umask) and made every file world-readable.
     *
     * Opens up only directories that are exactly 0700, owned by this app's uid, shipped by a
     * package (listed in dpkg's `*.list` files — so data directories created later, like a
     * database's 0700 data dir, are never touched) and not one Ubuntu itself keeps private.
     * Never crosses into another filesystem (a root-chroot session may still have /dev, /proc,
     * /sys and /tmp bind-mounted under the rootfs) nor out of the rootfs.
     */
    private fun repairLegacyModes(rootfs: File) {
        val marker = File(rootfs, MODES_MARKER)
        if (marker.exists() || !File(rootfs, "bin/bash").exists()) return
        val uid = Os.getuid()
        val rootStat = Os.lstat(rootfs.absolutePath)
        val rootCanonical = rootfs.canonicalPath
        var fixed = 0

        val candidates = packagedPaths(rootfs) + STANDARD_DIRS.map { "/$it" } + "/"
        for (path in candidates) {
            val rel = path.trim('/')
            if (keepPrivate(rel)) continue
            val dir = if (rel.isEmpty()) rootfs else File(rootfs, rel)
            val st = runCatching { Os.lstat(dir.absolutePath) }.getOrNull() ?: continue
            if (!OsConstants.S_ISDIR(st.st_mode) || st.st_uid != uid || st.st_dev != rootStat.st_dev) continue
            if ((st.st_mode and PERM_MASK) != OWNER_RWX) continue   // only the umask's exact signature
            val canonical = dir.canonicalPath
            if (canonical != rootCanonical && !canonical.startsWith(rootCanonical + File.separator)) continue
            val mode = if (rel in STICKY_DIRS) MODE_1777 else ((st.st_mode and MODE_MASK) or MODE_755)
            if (chmodQuietly(dir, mode)) fixed++
        }

        // World-readable password hashes (the old applyMode made every file readable by all).
        var hidden = 0
        for (rel in listOf("etc/shadow", "etc/gshadow", "etc/shadow-", "etc/gshadow-")) {
            val f = File(rootfs, rel)
            val st = runCatching { Os.lstat(f.absolutePath) }.getOrNull() ?: continue
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_uid != uid || (st.st_mode and OTHER_RWX) == 0) continue
            if (chmodQuietly(f, (st.st_mode and MODE_MASK) and OTHER_RWX.inv())) hidden++
        }

        marker.writeText("1\n")
        AppLog.i(TAG, "repairLegacyModes(${rootfs.parentFile?.name}): opened $fixed directories, hid $hidden password files")
    }

    /** Every path dpkg installed (from /var/lib/dpkg/info/\*.list), as absolute guest paths. */
    private fun packagedPaths(rootfs: File): Set<String> {
        val info = File(rootfs, "var/lib/dpkg/info")
        val lists = info.listFiles { f -> f.name.endsWith(".list") } ?: return emptySet()
        val paths = HashSet<String>()
        for (list in lists) {
            runCatching { list.forEachLine { line -> if (line.startsWith("/")) paths += line.removeSuffix("/.") } }
        }
        return paths
    }

    /** Standard directories that no dpkg list names (base-files' postinst creates them), checked
     *  by [repairLegacyModes] as well. Found missing on a real rootfs: /usr/local/bin is in PATH. */
    private val STANDARD_DIRS = listOf(
        "usr/local", "usr/local/bin", "usr/local/etc", "usr/local/games", "usr/local/include",
        "usr/local/lib", "usr/local/sbin", "usr/local/share", "usr/local/share/man", "usr/local/src",
        "media", "mnt", "srv", "etc/opt", "var/opt", "var/local", "var/mail", "run/lock",
        "var/lib/dpkg/triggers",
    )

    /** World-writable + sticky in Ubuntu, like /tmp. */
    private val STICKY_DIRS = setOf("tmp", "var/tmp", "run/lock")

    /** Directories Ubuntu itself keeps 0700 (or that hold someone's private files) — left alone. */
    private fun keepPrivate(rel: String): Boolean =
        rel == "root" || rel.startsWith("root/") || rel.startsWith("home/") ||
            rel == "var/cache/ldconfig" || rel.endsWith("/partial") || rel.contains("private") ||
            rel.startsWith("var/lib/polkit-1") || rel.startsWith("etc/polkit-1") ||
            rel.startsWith("var/lib/sudo") || rel.startsWith("etc/credstore") ||
            rel.startsWith("var/spool/cron")

    private fun tryOpenAsset(context: Context, assetName: String): Pair<InputStream, String>? =
        runCatching { Pair(context.assets.open(assetName), assetName) }.getOrNull()

    private fun isSymlink(file: File): Boolean = runCatching { Os.lstat(file.absolutePath); true }.getOrDefault(false)
}
