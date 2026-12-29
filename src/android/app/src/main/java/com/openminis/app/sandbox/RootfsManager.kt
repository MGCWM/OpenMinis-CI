package com.openminis.app.sandbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Paths
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Observable state for rootfs installation. Mirrors the conceptual iOS
 * `downloadRootfs(progress:)` contract: discrete phases with a 0..1 fraction
 * during the long-running extract step. Neither platform actually downloads
 * the rootfs from the network today — it ships bundled as an asset — so
 * "progress" tracks asset-stream consumption (compressed bytes) instead of
 * HTTP transfer. The fraction semantics are identical from the UI's viewpoint.
 */
sealed class RootfsInstallState {
    object Idle : RootfsInstallState()
    object Preparing : RootfsInstallState()
    /** progress in 0f..1f, based on compressed asset bytes consumed. */
    data class Extracting(val progress: Float) : RootfsInstallState()
    object Finalizing : RootfsInstallState()
    object Installed : RootfsInstallState()
    data class Failed(val error: String) : RootfsInstallState()
}

/**
 * Manages Ubuntu Linux rootfs installation and PRoot binary extraction.
 * Corresponds to iOS RootfsManager.swift.
 */
class RootfsManager private constructor(private val context: Context) {

    val rootfsDir: File = File(context.filesDir, "ubuntu-rootfs")
    val prootBinary: File = File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    private val archFile: File get() = File(rootfsDir, ".arch")
    private val distroFile: File get() = File(rootfsDir, ".distro")

    val isInstalled: Boolean
        get() = rootfsDir.exists() && archFile.exists() &&
                archFile.readText().trim() == ARCH &&
                distroFile.exists() && distroFile.readText().trim() == DISTRO

    /**
     * Observable install progress. UI layers (OnboardingScreen,
     * RootfsManagementScreen) bind this and render a progress bar during
     * `installIfNeeded()` / `reset()`. Emits `Installed` on success and
     * `Failed` on error so callers can surface retry affordances.
     */
    private val _installState = MutableStateFlow<RootfsInstallState>(
        if (isInstalled) RootfsInstallState.Installed else RootfsInstallState.Idle
    )
    val installState: StateFlow<RootfsInstallState> = _installState.asStateFlow()

    /** [audit2-C5] Serialises install/reset/restore: boot extraction and a
     *  management-page reset must never interleave on the same tree. */
    private val installMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * [audit2-C2] Make [file] safe for a host-side write inside the rootfs.
     * The guest can plant symlinks anywhere in its tree; following one would
     * let the host (app uid) write into app-private storage outside the
     * sandbox. Refuses when the existing parent chain resolves outside
     * [rootfsDir]; deletes a symlinked final component so the write creates
     * a fresh regular file instead of following the link.
     */
    private fun prepareRootfsWrite(file: File): Boolean {
        val root = runCatching { rootfsDir.canonicalFile }.getOrNull() ?: return false
        val parent = file.parentFile ?: return false
        // Deepest existing ancestor must already resolve inside the rootfs
        // before mkdirs creates anything through a planted link.
        var ancestor: File? = parent
        while (ancestor != null && !ancestor.exists() && !Files.isSymbolicLink(ancestor.toPath())) {
            ancestor = ancestor.parentFile
        }
        val ancestorCanonical = ancestor?.let { runCatching { it.canonicalFile }.getOrNull() } ?: return false
        if (ancestorCanonical != root && !ancestorCanonical.path.startsWith(root.path + File.separator)) {
            Log.w(TAG, "[audit2-C2] refusing host write outside rootfs: $file")
            return false
        }
        parent.mkdirs()
        val parentCanonical = runCatching { parent.canonicalFile }.getOrNull() ?: return false
        if (parentCanonical != root && !parentCanonical.path.startsWith(root.path + File.separator)) {
            Log.w(TAG, "[audit2-C2] refusing host write outside rootfs: $file")
            return false
        }
        if (Files.isSymbolicLink(file.toPath())) file.delete()
        return true
    }

    /** mkdirs that refuses to create/follow a guest-planted symlink dir. */
    private fun prepareRootfsDir(dir: File): Boolean {
        if (Files.isSymbolicLink(dir.toPath())) dir.delete()
        // Reuse the write guard on a probe child to validate the chain.
        if (!prepareRootfsWrite(File(dir, ".minis-probe"))) return false
        File(dir, ".minis-probe").delete()
        return dir.isDirectory || dir.mkdirs()
    }

    /**
     * Install Ubuntu rootfs from assets if not already present.
     * Extracts ubuntu-base.tar.gz using manual POSIX tar parsing.
     * Progress is published to [installState] (Preparing → Extracting(f) →
     * Finalizing → Installed / Failed).
     */
    suspend fun installIfNeeded() = installMutex.withLock { installIfNeededLocked() }

    private suspend fun installIfNeededLocked() = withContext(Dispatchers.IO) {
        if (isInstalled) {
            Log.d(TAG, "Rootfs already installed at $rootfsDir")
            _installState.value = RootfsInstallState.Installed
            return@withContext
        }

        try {
            _installState.value = RootfsInstallState.Preparing
            Log.i(TAG, "Installing Ubuntu rootfs...")

            // Clean up any partial install
            if (rootfsDir.exists()) {
                rootfsDir.deleteRecursively()
            }
            rootfsDir.mkdirs()

            // Extract rootfs from assets.
            // AAPT may decompress .tar.gz → .tar automatically, so try both names.
            val assetName = try {
                context.assets.open(ROOTFS_ASSET).close()
                ROOTFS_ASSET
            } catch (_: java.io.FileNotFoundException) {
                ROOTFS_ASSET_TAR
            }

            // Asset size for progress calculation — compressed length (for .gz)
            // or uncompressed length (for .tar). openFd() fails for 0-length
            // assets on some devices; fall back to 0 which disables progress.
            val assetTotal: Long = try {
                context.assets.openFd(assetName).use { it.length }
            } catch (_: Exception) { 0L }

            // Emit an initial 0% so the UI flips from Preparing → progress bar.
            _installState.value = RootfsInstallState.Extracting(0f)

            context.assets.open(assetName).use { rawAsset ->
                // Wrap the ASSET stream (not the gzip stream) so progress tracks
                // compressed bytes consumed — monotonic and matches the size we
                // have a total for. Throttle updates to avoid flooding the StateFlow.
                val progressStream = ProgressInputStream(rawAsset, assetTotal) { fraction ->
                    _installState.value = RootfsInstallState.Extracting(fraction)
                }
                val entryCount = if (assetName.endsWith(".gz")) {
                    GZIPInputStream(progressStream).use { gzipStream ->
                        extractTar(gzipStream, rootfsDir)
                    }
                } else {
                    extractTar(progressStream, rootfsDir)
                }
                // Integrity gate: a truncated/corrupt archive must never be
                // marked installed (extractTar already throws on partial
                // headers/data and path escapes; this catches an archive
                // that ends cleanly but is not a Ubuntu rootfs).
                // etc/os-release is a symlink to ../usr/lib/os-release and
                // symlink materialization can fail on app-private storage,
                // so accept either location as the Ubuntu marker.
                val osRelease = File(rootfsDir, "etc/os-release").isFile ||
                    File(rootfsDir, "usr/lib/os-release").isFile
                if (entryCount == 0 || !osRelease) {
                    throw java.io.IOException(
                        "Rootfs archive failed integrity check: $entryCount entries, " +
                            "os-release ${if (osRelease) "present" else "missing"}"
                    )
                }
            }

            _installState.value = RootfsInstallState.Finalizing

            configureUbuntuGuest()
            deleteLegacyAlpineRootfs()

            // Pre-create /var/minis directories. Mirrors iOS
            // RootfsManager.swift:76-80 (attachments/offloads/workspace/skills/
            // shared) plus Android-specific `memory` kept from prior parity work.
            // T219-6: also pre-create `mounts/` so PRoot's `-b host:/var/minis/mounts/<name>`
            // has the parent directory to bind into; without this, PRoot silently
            // skips bind mounts whose target path doesn't exist.
            val minisSubdirs = listOf("attachments", "offloads", "workspace", "skills", "memory", "shared", "mounts", "docs")
            for (subdir in minisSubdirs) {
                prepareRootfsDir(File(rootfsDir, "var/minis/$subdir"))
            }

            // Pre-create /opt/bin — appears in PATH so users can drop third-party
            // binaries here without first `mkdir -p`. Matches iOS PATH layout.
            prepareRootfsDir(File(rootfsDir, "opt/bin"))

            // Write resolv.conf from system DNS (fallback to 8.8.8.8)
            refreshDns()

            // Markers last: isInstalled must only turn true once extraction
            // and finalization have fully succeeded, so a failed install is
            // retried from scratch instead of being trusted forever.
            if (prepareRootfsWrite(archFile)) archFile.writeText(ARCH)
            if (prepareRootfsWrite(distroFile)) distroFile.writeText(DISTRO)

            // Flag a fresh install so MirrorSpeedTestViewModel.autoDetectOnceIfNeeded()
            // picks the fastest mirror for each category on first boot.
            context.getSharedPreferences("mirror_settings", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("rootfs.freshInstall", true)
                .apply()

            Log.i(TAG, "Rootfs installation complete")
            _installState.value = RootfsInstallState.Installed
        } catch (t: Throwable) {
            Log.e(TAG, "Rootfs installation failed", t)
            _installState.value = RootfsInstallState.Failed(t.message ?: t.javaClass.simpleName)
            throw t
        }
    }

    /** Directory containing extracted native libraries (read-only, executable). */
    val nativeLibDir: File = File(context.applicationInfo.nativeLibraryDir)

    /**
     * Verify PRoot binary is available in the native library directory.
     */
    suspend fun installProotIfNeeded() = withContext(Dispatchers.IO) {
        if (!prootBinary.exists() || !prootBinary.canExecute()) {
            throw IllegalStateException(
                "PRoot binary not found at $prootBinary. " +
                "It should be auto-extracted from jniLibs."
            )
        }

        // No libtalloc staging: deps/build_proot.sh links talloc statically
        // (the binary carries no DT_NEEDED for libtalloc.so), so there is no
        // shared object to version-rename. Older builds shipped libtalloc.so
        // in jniLibs and copied it here as libtalloc.so.2.

        Log.d(TAG, "PRoot binary available at $prootBinary")
    }

    /**
     * Reset rootfs. Optionally keeps user data (/root).
     * Returns the backup directory if keepUserData is true, null otherwise.
     */
    suspend fun reset(keepUserData: Boolean = false): File? = installMutex.withLock { resetLocked(keepUserData) }

    private suspend fun resetLocked(keepUserData: Boolean = false): File? = withContext(Dispatchers.IO) {
        var backupDir: File? = null

        if (keepUserData) {
            val rootHome = File(rootfsDir, "root")
            if (rootHome.exists()) {
                backupDir = File(context.cacheDir, "rootfs-backup-root")
                backupDir.deleteRecursively()
                rootHome.copyRecursively(backupDir, overwrite = true)
            }
        }

        rootfsDir.deleteRecursively()
        installIfNeededLocked()

        // Restore user data
        if (backupDir != null && backupDir.exists()) {
            val rootHome = File(rootfsDir, "root")
            backupDir.copyRecursively(rootHome, overwrite = true)
            backupDir.deleteRecursively()
        }

        backupDir
    }

    /**
     * Calculate the total size of the rootfs directory in bytes.
     */
    /**
     * [PAR-261120-01] A walk of the whole tree, so only on request. It stops
     * when the calling coroutine is cancelled (the walk itself is blocking
     * and would otherwise run to the end).
     */
    suspend fun getRootfsSize(): Long = withContext(Dispatchers.IO) {
        if (!rootfsDir.exists()) return@withContext 0L
        val job = coroutineContext[kotlinx.coroutines.Job]
        com.openminis.app.data.session.SessionStorage.directorySizeOrNull(rootfsDir) { job?.isActive == false }
            ?: throw kotlinx.coroutines.CancellationException("rootfs size count cancelled")
    }

    /**
     * Restore user data from a backup directory into /root.
     */
    suspend fun restoreUserData(backupDir: File) = installMutex.withLock { restoreUserDataLocked(backupDir) }

    private suspend fun restoreUserDataLocked(backupDir: File) = withContext(Dispatchers.IO) {
        if (!backupDir.exists()) return@withContext
        val rootHome = File(rootfsDir, "root")
        rootHome.mkdirs()
        backupDir.copyRecursively(rootHome, overwrite = true)
        backupDir.deleteRecursively()
        Log.i(TAG, "User data restored from $backupDir")
    }

    /**
     * [T-android-storage-symlink-inflation] Third copy of the sizing walk —
     * routed through the shared one instead of keeping a following variant
     * alive here.
     *
     * This was hand-rolled recursion over `listFiles()`, and both `isDirectory`
     * and `length()` RESOLVE symlinks: a link to a directory was descended into
     * and its whole subtree counted again (once per link pointing at it), and a
     * link to a file was counted as a second copy of the target. That is the
     * same defect 754e65eac fixed in `SessionStorage.directorySize` and
     * `DebugRPCHandler.dirSize`, and missing it here is why the "Rootfs 管理"
     * screen still read 40.25 GB after the Storage screen had been corrected —
     * two screens sizing the same directory and disagreeing by an order of
     * magnitude.
     *
     * It was also the only one of the three with no cycle protection: a
     * `a/loop -> a` symlink recursed until StackOverflowError rather than
     * merely over-counting.
     */
    private fun calculateDirSize(dir: File): Long =
        com.openminis.app.data.session.SessionStorage.directorySize(dir)

    /**
     * Ensure session-specific directories exist on the host filesystem.
     */
    fun ensureSessionDirs(sessionId: String) {
        val sessionBase = File(context.filesDir, "minis-sessions/$sessionId")
        val subdirs = listOf("attachments", "offloads", "workspace", "browser")
        for (subdir in subdirs) {
            File(sessionBase, subdir).mkdirs()
        }
    }

    /**
     * Read system DNS servers and search domains from ConnectivityManager,
     * then write resolv.conf into the Alpine rootfs.
     * Mirrors iOS ISHKernel.configureDns / refreshDns.
     * Falls back to 8.8.8.8 / 8.8.4.4 if no system DNS available.
     *
     * [FIX-261029-05] GH #497: [linkProperties] is the default network's, as
     * NetworkMonitor's default-network callback delivers them; without it the
     * active network is read now. [noNetwork] means there is no default
     * network at all, so only the public fallback can answer. Synchronized:
     * the callback, boot and the Settings page can all call this, and the last
     * write must be the newest network's.
     */
    @Synchronized
    fun refreshDns(linkProperties: LinkProperties? = null, noNetwork: Boolean = false) {
        if (!rootfsDir.exists()) return

        // [T-container-network-dns] (OpenMinis#396) Custom mode: the user's
        // servers, verbatim, on every call — install, boot and each network
        // change all land here, so a network switch can no longer wash them
        // out. Custom with no usable server resolves to System (see
        // ContainerDns.plan), so this can never write a resolv.conf with no
        // nameserver. Auto (the default) is the code below, unchanged.
        val plan = ContainerDns.plan(context)
        if (plan is ContainerDns.Plan.Custom) {
            Log.i(TAG, "[DNS] custom mode: ${plan.servers.joinToString(", ")}")
            writeResolvConf(ContainerDns.customResolvConf(plan.servers))
            return
        }

        var domains: String? = null
        val servers = mutableListOf<String>()
        if (!noNetwork) {
            try {
                val linkProps: LinkProperties? = linkProperties ?: run {
                    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    val network = cm?.activeNetwork
                    if (network != null) cm.getLinkProperties(network) else null
                }
                if (linkProps != null) {
                    domains = linkProps.domains
                    linkProps.dnsServers.mapNotNullTo(servers) { it.hostAddress }
                }
            } catch (e: Exception) {
                Log.w(TAG, "[DNS] Failed to read system DNS: ${e.message}")
            }
        }
        if (servers.isEmpty()) Log.i(TAG, "[DNS] no system DNS — using fallback: 8.8.8.8, 8.8.4.4")

        writeResolvConf(autoResolvConf(domains, servers))
    }

    private fun writeResolvConf(content: String) {
        try {
            val file = File(rootfsDir, "etc/resolv.conf")
            // [audit2-C2] Never read/write through a guest-planted symlink.
            if (!prepareRootfsWrite(file)) return
            // [FIX-261029-05] Unchanged: nothing to write, nothing to tell.
            if (file.isFile && runCatching { file.readText() }.getOrNull() == content) return
            file.writeText(content)
            Log.i(TAG, "[DNS] resolv.conf updated:\n$content")
            // The shell's transparent forwarding takes its resolver list from
            // this file. Its own network callback can run before this write,
            // so it would keep the previous network's servers until the next
            // change; tell it the file moved on.
            com.openminis.app.network.ShellTransparentNet.sync("resolv.conf changed")
        } catch (e: Exception) {
            Log.e(TAG, "[DNS] Failed to write resolv.conf: ${e.message}")
        }
    }

    /**
     * Copy every file under `assets/default_mount/` into the rootfs, preserving
     * the directory layout. Mirrors iOS RootfsManager.applyDefaultMountOverlay
     * (src/ios/iSH/RootfsManager.swift:153-225) — runs on every boot so shipping
     * updated profile scripts / URL wrappers with an app release just works.
     *
     * Files under `bin` / `sbin` paths get the execute bit set. Existing files
     * are overwritten so users see the latest shipped version even if they
     * previously edited the file — matching iOS behavior.
     *
     * Ubuntu-base ships a deb822 `ubuntu.sources` aimed at archive.ubuntu.com
     * (amd64). arm64 packages live on ports.ubuntu.com; disable the stock
     * file so overlay `etc/apt/sources.list` is the only source.
     */
    private fun configureUbuntuGuest() {
        if (!rootfsDir.exists()) return
        val deb822 = File(rootfsDir, "etc/apt/sources.list.d/ubuntu.sources")
        if (Files.isSymbolicLink(deb822.toPath())) deb822.delete()
        if (deb822.exists()) {
            val disabled = File(rootfsDir, "etc/apt/sources.list.d/ubuntu.sources.disabled")
            if (disabled.exists()) disabled.delete()
            if (!deb822.renameTo(disabled)) {
                deb822.delete()
            }
        }
        // [T-guest-tmpdir] The guest's own temp dirs must exist and be
        // writable — every shell command inherits TMPDIR=/tmp from the app
        // (see PRootKernel), and tools that drop privileges still need them.
        for (rel in listOf("tmp", "var/tmp")) {
            val dir = File(rootfsDir, rel)
            if (Files.isSymbolicLink(dir.toPath())) dir.delete()
            if (!dir.exists()) dir.mkdirs()
            dir.setReadable(true, false)
            dir.setWritable(true, false)
            dir.setExecutable(true, false)
        }

        val hosts = File(rootfsDir, "etc/hosts")
        if ((!hosts.exists() || hosts.length() < 8) && prepareRootfsWrite(hosts)) {
            hosts.writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n")
        }
        installBundledAndroidSdkTools()
    }

    /**
     * Unpack vendored aarch64 aapt2/zipalign/adb into `/opt/android-sdk`.
     * Google's official build-tools are x86_64; these binaries are AOSP static
     * aarch64 builds (lzhiyong/android-sdk-tools 35.0.2).
     */
    private fun installBundledAndroidSdkTools() {
        val marker = File(rootfsDir, "opt/android-sdk/.minis-sdk-tools")
        val input = try {
            context.assets.open(SDK_TOOLS_ASSET)
        } catch (t: Throwable) {
            Log.w(TAG, "Bundled aarch64 SDK tools asset missing: ${t.message}")
            return
        }
        try {
            input.use { raw ->
                ZipInputStream(raw).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val name = entry.name.replace('\\', '/').trimStart('/')
                        if (name.isEmpty() || name.contains("..")) continue
                        val destRel = when {
                            name.startsWith("build-tools/") ->
                                "opt/android-sdk/build-tools/$SDK_BUILD_TOOLS_REV/" +
                                    name.removePrefix("build-tools/")
                            name.startsWith("platform-tools/") ->
                                "opt/android-sdk/$name"
                            else -> continue
                        }
                        val out = File(rootfsDir, destRel)
                        if (entry.isDirectory || name.endsWith("/")) {
                            prepareRootfsDir(out)
                            continue
                        }
                        if (!prepareRootfsWrite(out)) {
                            // Drain the entry without writing it anywhere.
                            val drain = ByteArray(8192)
                            while (zis.read(drain) >= 0) { /* discard */ }
                            continue
                        }
                        out.outputStream().use { zis.copyTo(it) }
                        out.setExecutable(true, false)
                    }
                }
            }
            for (rel in listOf(
                "opt/android-sdk/build-tools/$SDK_BUILD_TOOLS_REV/source.properties",
                "opt/android-sdk/platform-tools/source.properties",
            )) {
                val props = File(rootfsDir, rel)
                if (prepareRootfsWrite(props)) {
                    props.writeText("Pkg.UserSrc=false\nPkg.Revision=$SDK_BUILD_TOOLS_REV\n")
                }
            }
            val gradleProps = File(rootfsDir, "root/.gradle/gradle.properties")
            if (!prepareRootfsWrite(gradleProps)) return
            // (inside input.use try; return exits installBundledAndroidSdkTools)
            val override =
                "android.aapt2FromMavenOverride=/opt/android-sdk/build-tools/$SDK_BUILD_TOOLS_REV/aapt2"
            val existing = if (gradleProps.exists()) gradleProps.readText() else ""
            if (!existing.contains("android.aapt2FromMavenOverride")) {
                gradleProps.appendText(
                    if (existing.isEmpty() || existing.endsWith("\n")) "$override\n" else "\n$override\n",
                )
            }
            if (prepareRootfsWrite(marker)) marker.writeText("$SDK_BUILD_TOOLS_REV\n")
            Log.i(TAG, "Installed bundled aarch64 SDK tools $SDK_BUILD_TOOLS_REV")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to install bundled aarch64 SDK tools: ${t.message}", t)
        }
    }

    /** Drop the previous Alpine extract so it doesn't sit around after the distro switch. */
    private fun deleteLegacyAlpineRootfs() {
        val legacy = File(context.filesDir, "alpine-rootfs")
        if (legacy.exists()) {
            Log.i(TAG, "Deleting legacy Alpine rootfs at $legacy")
            legacy.deleteRecursively()
        }
    }

    /**
     * No-op when the asset dir is missing or the rootfs hasn't been extracted.
     */
    suspend fun applyDefaultMountOverlay() = withContext(Dispatchers.IO) {
        if (!rootfsDir.exists()) {
            Log.d(TAG, "[DefaultMount] rootfs missing, skipping overlay")
            return@withContext
        }

        // [T-git-createobject-rename] #409: before any shell can run git,
        // repair the invalid core.createObject an older minis.sh wrote.
        migrateSystemGitConfig()

        // AssetManager.list() returns an empty array for both "leaf file" and
        // "missing path", so probe for children before recursing — otherwise
        // a missing overlay dir would be mistaken for a single leaf file.
        val rootEntries = try {
            context.assets.list(DEFAULT_MOUNT_ASSET)
        } catch (t: Throwable) {
            null
        }
        if (rootEntries.isNullOrEmpty()) {
            Log.d(TAG, "[DefaultMount] no default_mount assets found, skipping overlay")
            return@withContext
        }

        val startNs = System.nanoTime()
        var fileCount = 0
        try {
            fileCount = copyAssetDir(DEFAULT_MOUNT_ASSET, rootfsDir)
            configureUbuntuGuest()
            injectHostCaBundle()
        } catch (t: Throwable) {
            Log.w(TAG, "[DefaultMount] overlay failed: ${t.message}", t)
            return@withContext
        }

        // Mirror iOS removeExternallyManagedMarker() — drop PEP 668 marker so
        // `pip install` Just Works inside this embedded Alpine rootfs even
        // when the shipped pip.conf isn't being read (e.g. pip invoked with
        // --isolated or via a venv). Safe: this is a single-tenant sandbox.
        val markerRemoved = removeExternallyManagedMarker()

        // [T-mcp-cli-readonly-android] Make the shipped minis-mcp-cli Python lib
        // read-only inside the guest so a user can't `vi`-tamper the bundled
        // scripts (mirrors iOS #707). Scoped to /usr/local/lib/minis-mcp-cli/
        // ONLY — the wrapper at /usr/local/bin/minis-mcp-cli stays executable +
        // writable (app-managed). Re-applied on every boot AFTER the copy; the
        // copyAssetDir leaf-copy above re-opens read-only files writable first,
        // so the next app-upgrade overlay still overwrites cleanly.
        val lockedCount = lockMcpCliLibReadOnly()

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        Log.i(TAG, "[DefaultMount] Done. $fileCount file(s) overlaid, $markerRemoved EXTERNALLY-MANAGED marker(s) removed, $lockedCount minis-mcp-cli lib path(s) locked read-only in %.1fms".format(elapsedMs))
    }

    /**
     * Write the host trust store into the guest so apt/curl/git/pip/node have
     * a CA bundle even when ubuntu-base hash-symlinks failed to extract or
     * `update-ca-certificates` never ran.
     *
     * Must run on the **host**. Android 14+ moved CAs into the conscrypt APEX
     * while `/system/etc/security/cacerts/` is often an empty stub — scanning
     * only that path yields "no CA chain". The "AndroidCAStore" KeyStore is
     * the public API that still works when the APEX dir is SELinux-blocked.
     * Filesystem dirs are a fallback and also supply OpenSSL hash `.0` files
     * (copied, never symlinked at Android paths the guest cannot follow).
     */
    private fun injectHostCaBundle() {
        val pem = StringBuilder()
        try {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null)
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val cert = ks.getCertificate(aliases.nextElement()) as? X509Certificate ?: continue
                appendPem(pem, cert)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "[CA] AndroidCAStore export failed: ${t.message}")
        }
        val guestCerts = File(rootfsDir, "etc/ssl/certs")
        if (!prepareRootfsDir(guestCerts)) return
        var source = "AndroidCAStore"
        if (pem.length < 2048) {
            for (dirPath in HOST_CA_DIRS) {
                val dir = File(dirPath)
                val extra = loadPemFromHostDir(dir) ?: continue
                pem.setLength(0)
                pem.append(extra)
                copyHostCaHashFiles(dir, guestCerts)
                source = dirPath
                Log.i(TAG, "[CA] AndroidCAStore insufficient (${pem.length} bytes); using filesystem $dirPath")
                break
            }
        } else {
            for (dirPath in HOST_CA_DIRS) {
                if (copyHostCaHashFiles(File(dirPath), guestCerts) > 0) break
            }
        }
        if (pem.length < 2048) {
            Log.w(TAG, "[CA] host bundle too small (${pem.length}); leaving guest certs (HTTPS may fall back to HTTP)")
            return
        }
        val dest = File(guestCerts, "ca-certificates.crt")
        if (!prepareRootfsWrite(dest)) return
        dest.writeText(pem.toString())
        dest.setReadable(true, false)
        val copies = listOf(
            File(rootfsDir, "usr/lib/ssl/cert.pem"),
            File(rootfsDir, "etc/ssl/cert.pem"),
        )
        for (copy in copies) {
            try {
                if (!prepareRootfsWrite(copy)) continue
                dest.copyTo(copy, overwrite = true)
            } catch (t: Throwable) {
                Log.w(TAG, "[CA] failed to copy bundle to ${copy.name}: ${t.message}")
            }
        }
        prepareRootfsDir(File(rootfsDir, "usr/local/share/ca-certificates"))
        Log.i(TAG, "[CA] injected $source (${pem.length} bytes) → ${dest.absolutePath}")
    }

    private fun appendPem(pem: StringBuilder, cert: X509Certificate) {
        pem.append("-----BEGIN CERTIFICATE-----\n")
        pem.append(Base64.encodeToString(cert.encoded, Base64.DEFAULT).trim())
        pem.append("\n-----END CERTIFICATE-----\n")
    }

    /**
     * Read a host CA directory. Empty-but-present dirs (Android 14+
     * `/system/etc/security/cacerts`) must not count as a hit.
     */
    private fun loadPemFromHostDir(dir: File): String? {
        val files = try {
            dir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return null
        if (files.isEmpty()) return null
        val pem = StringBuilder()
        val cf = try {
            CertificateFactory.getInstance("X.509")
        } catch (_: Exception) {
            null
        }
        for (f in files) {
            if (!f.isFile || f.length() == 0L) continue
            val bytes = try {
                f.readBytes()
            } catch (_: Exception) {
                continue
            }
            val text = String(bytes, Charsets.ISO_8859_1)
            if (text.contains("BEGIN CERTIFICATE")) {
                pem.append(text)
                if (!text.endsWith("\n")) pem.append('\n')
            } else if (cf != null) {
                try {
                    val cert = cf.generateCertificate(bytes.inputStream()) as? X509Certificate ?: continue
                    appendPem(pem, cert)
                } catch (_: Exception) {
                }
            }
        }
        return if (pem.length >= 2048) pem.toString() else null
    }

    private fun copyHostCaHashFiles(dir: File, guestCerts: File): Int {
        val files = try {
            dir.listFiles()
        } catch (_: Exception) {
            null
        } ?: return 0
        var n = 0
        for (f in files) {
            if (!f.isFile || f.length() == 0L) continue
            try {
                val target = File(guestCerts, f.name)
                if (!prepareRootfsWrite(target)) continue
                f.copyTo(target, overwrite = true)
                n++
            } catch (_: Exception) {
            }
        }
        if (n > 0) Log.i(TAG, "[CA] copied $n hash certs from ${dir.path}")
        return n
    }

    /**
     * Rewrite guest `/etc/localtime` + `/etc/timezone` from the current device
     * zone. [ExecutionCoordinator.broadcastTimezoneChange] only updates the TZ
     * env var used by new shells; glibc `date` and Python fall back to the
     * symlink, which otherwise stays on the zone from boot.
     */
    suspend fun applyHostTimezone() = withContext(Dispatchers.IO) {
        if (!isInstalled) return@withContext
        val zoneId = java.util.TimeZone.getDefault().toZoneId().id
        try {
            val localtime = File(rootfsDir, "etc/localtime")
            val target = File(rootfsDir, "usr/share/zoneinfo/$zoneId")
            if (!target.exists()) {
                Log.w(TAG, "[TzSync] zoneinfo missing for '$zoneId' — keeping UTC")
                return@withContext
            }
            val want = "../usr/share/zoneinfo/$zoneId"
            val current = runCatching {
                Files.readSymbolicLink(localtime.toPath()).toString()
            }.getOrNull()
            val tzFile = File(rootfsDir, "etc/timezone")
            val tzCurrent = runCatching { tzFile.readText().trim() }.getOrNull()
            if (current == want && tzCurrent == zoneId) return@withContext
            localtime.delete()
            try {
                Files.createSymbolicLink(localtime.toPath(), Paths.get(want))
            } catch (_: Exception) {
                // App-private storage can reject symlinks; a regular copy of
                // zoneinfo works for glibc just as well.
                target.copyTo(localtime, overwrite = true)
            }
            if (prepareRootfsWrite(tzFile)) tzFile.writeText("$zoneId\n")
            Log.i(TAG, "[TzSync] /etc/localtime -> $want (device zone $zoneId)")
        } catch (t: Throwable) {
            Log.w(TAG, "[TzSync] failed to align /etc/localtime with $zoneId: ${t.message}")
        }
    }

    /**
     * [T-mcp-cli-readonly-android] Set the `/usr/local/lib/minis-mcp-cli/`
     * subtree read-only for the guest: directories 0555 (read+execute, no
     * write), files 0444 (read-only). Java's File API has no octal chmod, so
     * we use setWritable(false, false) + setReadable(true, false)
     * (+ setExecutable(true, false) on dirs) — the `false` ownerOnly arg makes
     * the permission apply to all users, matching the setReadable style used
     * for libtalloc above. Returns the number of paths adjusted; 0 if the lib
     * dir is absent. Idempotent — the pre-copy unlock in copyAssetDir keeps the
     * upgrade path working across boots.
     */
    private fun lockMcpCliLibReadOnly(): Int {
        val libDir = File(rootfsDir, "usr/local/lib/minis-mcp-cli")
        if (Files.isSymbolicLink(libDir.toPath()) || !libDir.isDirectory) return 0
        var count = 0
        // walkBottomUp so child files are locked before their parent dir loses
        // write — dir mode doesn't gate chmod of already-visited children, but
        // bottom-up keeps the intent clear and avoids any traversal surprise.
        for (f in libDir.walkBottomUp()) {
            // [audit2-C2] chmod follows symlinks; never touch a planted link's target.
            if (Files.isSymbolicLink(f.toPath())) continue
            f.setWritable(false, false)
            f.setReadable(true, false)
            if (f.isDirectory) f.setExecutable(true, false)
            count++
        }
        return count
    }

    /**
     * Remove the PEP 668 EXTERNALLY-MANAGED marker file from every
     * `usr/lib/python3*` directory in the rootfs. Mirrors iOS
     * RootfsManager.removeExternallyManagedMarker (src/ios/iSH/RootfsManager.swift:228-239).
     * Returns the number of markers removed.
     */
    /**
     * [T-git-createobject-rename] openminis/openminis#409: older builds ran
     * `git config --system core.createObject copy` from minis.sh. `copy` is
     * not a valid value, so every git command in the sandbox died with
     * "invalid mode for object creation". Removes that line from the guest's
     * /etc/gitconfig on the host side (no shell needed). Everything else in
     * the file is kept byte for byte; running it again changes nothing.
     * Returns the number of lines removed.
     */
    private fun migrateSystemGitConfig(): Int = migrateGitConfigFile(File(rootfsDir, "etc/gitconfig"))

    private fun removeExternallyManagedMarker(): Int {
        val usrLib = File(rootfsDir, "usr/lib")
        val children = usrLib.listFiles() ?: return 0
        var removed = 0
        for (entry in children) {
            if (!entry.name.startsWith("python3")) continue
            val marker = File(entry, "EXTERNALLY-MANAGED")
            if (marker.exists() && marker.delete()) {
                Log.i(TAG, "[DefaultMount] Removed EXTERNALLY-MANAGED from ${entry.name}")
                removed++
            }
        }
        return removed
    }

    /**
     * Recursively copy an assets path into [targetBase]. Returns the number of
     * regular files written. Files under /bin/, /sbin/, /usr/bin/, /usr/sbin/,
     * /usr/local/bin/, /usr/local/sbin/ get the execute bit set.
     */
    private fun copyAssetDir(assetPath: String, targetBase: File, prefix: String = ""): Int {
        val entries = context.assets.list(assetPath) ?: return 0
        if (entries.isEmpty()) {
            // Leaf: asset is a file. Copy it.
            val dest = File(targetBase, prefix)
            // [audit2-C2] Overlay runs every boot over a guest-writable tree:
            // refuse a parent chain escaping the rootfs, replace a planted
            // final symlink with a regular file.
            if (!prepareRootfsWrite(dest)) return 0
            // [T-mcp-cli-readonly-android] A prior boot may have set this file
            // (and its dir) read-only — the minis-mcp-cli lib subtree, locked
            // below. Re-open both writable before overwriting, otherwise an app
            // upgrade can't replace the shipped file: truncating an existing
            // file needs write on the FILE, and creating a new one needs write
            // on the PARENT DIR. No-op when already writable / not yet present.
            dest.parentFile?.setWritable(true, true)
            if (dest.exists()) dest.setWritable(true, true)
            context.assets.open(assetPath).use { input ->
                dest.outputStream().use { out -> input.copyTo(out) }
            }
            if (isUnderBinDir(prefix)) {
                dest.setExecutable(true, false)
            }
            return 1
        }
        var count = 0
        for (name in entries) {
            val childAsset = "$assetPath/$name"
            val childPrefix = if (prefix.isEmpty()) name else "$prefix/$name"
            count += copyAssetDir(childAsset, targetBase, childPrefix)
        }
        return count
    }

    private fun isUnderBinDir(relativePath: String): Boolean {
        val normalized = "/$relativePath"
        return BIN_DIR_PREFIXES.any { normalized.startsWith(it) }
    }

    // --- POSIX tar extraction ---

    /**
     * Extract a POSIX tar stream into the target directory.
     * Handles regular files, directories, and symlinks.
     * Does not depend on any external library.
     */
    /**
     * Resolve a tar entry name inside [base]. `.`/`..` segments are folded
     * lexically; a name that would escape [base] (leading `../`, or `a/../../`)
     * throws instead of writing outside the rootfs. Absolute names are taken
     * as rootfs-relative, as tar extraction conventionally does. Returns
     * [base] itself for the archive's own `./` root entry.
     */
    internal fun resolveTarEntry(base: File, fullName: String): File {
        val stack = mutableListOf<String>()
        for (part in fullName.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) {
                        throw java.io.IOException("Tar entry escapes target directory: $fullName")
                    }
                    stack.removeAt(stack.lastIndex)
                }
                else -> stack.add(part)
            }
        }
        if (stack.isEmpty()) return base
        return File(base, stack.joinToString("/"))
    }

    /**
     * True when [file]'s parent chain, after resolving any symlinks already
     * extracted, still lands inside [base]. Guards against a tar that plants
     * a symlink and then writes through it to a host path. The final
     * component is not resolved: replacing a symlink itself is fine.
     */
    private fun parentStaysInBase(base: File, file: File): Boolean {
        val parent = file.parentFile ?: return true
        val canonicalParent = parent.canonicalFile
        val canonicalBase = base.canonicalFile
        return canonicalParent == canonicalBase ||
            canonicalParent.path.startsWith(canonicalBase.path + File.separator)
    }

    internal fun extractTar(input: InputStream, targetDir: File): Int {
        val base = targetDir.canonicalFile
        base.mkdirs()
        val header = ByteArray(512)
        var entries = 0

        while (true) {
            val bytesRead = readFully(input, header)
            if (bytesRead == 0) break // clean EOF at a header boundary
            if (bytesRead < 512) {
                throw java.io.IOException(
                    "Truncated tar archive: partial header ($bytesRead of 512 bytes) after $entries entries"
                )
            }

            // Check for end-of-archive (two consecutive zero blocks)
            if (header.all { it == 0.toByte() }) break

            val name = extractString(header, 0, 100)
            val modeOctal = extractString(header, 100, 8)
            val sizeOctal = extractString(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()
            val linkName = extractString(header, 157, 100)
            val mode = modeOctal.trim().toIntOrNull(8) ?: 0

            // Handle GNU/POSIX long names via prefix field (bytes 345-500)
            val prefix = extractString(header, 345, 155)
            val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name

            if (fullName.isEmpty()) {
                throw java.io.IOException("Corrupt tar archive: entry with empty name after $entries entries")
            }
            if (header[124].toInt() and 0x80 != 0) {
                throw java.io.IOException("Unsupported tar entry size encoding (base-256) for $fullName")
            }
            val sizeText = sizeOctal.trim().trim('\u0000')
            val size = if (sizeText.isEmpty()) 0L else sizeText.toLongOrNull(8)
                ?: throw java.io.IOException("Corrupt tar archive: unparseable size '$sizeText' for $fullName")
            if (size < 0) {
                throw java.io.IOException("Corrupt tar archive: negative size $size for $fullName")
            }
            val outFile = resolveTarEntry(base, fullName)
            if (outFile != base && !parentStaysInBase(base, outFile)) {
                throw java.io.IOException("Tar entry escapes target directory via symlink: $fullName")
            }
            entries++

            when (typeFlag) {
                '5', 'D' -> {
                    // Directory (outFile may be base itself for "./")
                    if (Files.isSymbolicLink(outFile.toPath())) outFile.delete()
                    outFile.mkdirs()
                }
                '2' -> {
                    // Symbolic link. Android app-private storage often rejects
                    // createSymbolicLink; fall back to copying the referent so
                    // /etc/ssl/certs hash names still resolve (otherwise apt/curl
                    // report "no valid CA chain").
                    outFile.parentFile?.mkdirs()
                    if (outFile.exists() || Files.isSymbolicLink(outFile.toPath())) outFile.delete()
                    val linkPath = Paths.get(linkName)
                    try {
                        Files.createSymbolicLink(outFile.toPath(), linkPath)
                    } catch (_: Exception) {
                        val dest = if (linkPath.isAbsolute) {
                            // Guest-absolute target maps back into the rootfs.
                            resolveTarEntry(base, linkName.trimStart('/'))
                        } else {
                            // Relative target must stay inside the rootfs too;
                            // never copy a host file into the guest.
                            val parentRel = outFile.parentFile?.relativeToOrNull(base)?.path.orEmpty()
                            try {
                                resolveTarEntry(base, if (parentRel.isEmpty()) linkName else "$parentRel/$linkName")
                            } catch (_: java.io.IOException) {
                                null
                            }
                        }
                        try {
                            if (dest != null && dest.exists() && dest.isFile &&
                                dest.canonicalFile.path.startsWith(base.path + File.separator)
                            ) {
                                dest.copyTo(outFile, overwrite = true)
                            } else {
                                Log.w(TAG, "Failed to create symlink: $fullName -> $linkName")
                            }
                        } catch (t: Exception) {
                            Log.w(TAG, "Failed to materialize symlink $fullName: ${t.message}")
                        }
                    }
                }
                '0', '\u0000' -> {
                    // Regular file (type '0' or null/legacy). Never write
                    // through a pre-existing symlink at the target path.
                    if (Files.isSymbolicLink(outFile.toPath())) outFile.delete()
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { output ->
                        var remaining = size
                        val buf = ByteArray(8192)
                        while (remaining > 0) {
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n < 0) {
                                throw java.io.IOException(
                                    "Truncated tar archive: $fullName ended ${remaining} bytes early"
                                )
                            }
                            if (n == 0) continue
                            output.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    // Preserve executable permission from tar header
                    if (mode and 0b001_001_001 != 0) {
                        outFile.setExecutable(true, false)
                    }
                    // Skip padding to next 512-byte boundary
                    val remainder = (size % 512).toInt()
                    if (remainder != 0) {
                        skipFully(input, (512 - remainder).toLong())
                    }
                    continue // Already consumed data + padding
                }
                '1' -> {
                    // Hard link — create a copy. Target must resolve inside
                    // the rootfs; never copy a host file into the guest.
                    outFile.parentFile?.mkdirs()
                    if (Files.isSymbolicLink(outFile.toPath())) outFile.delete()
                    val linkTarget = resolveTarEntry(base, linkName.trimStart('/'))
                    if (linkTarget.exists() && linkTarget.isFile &&
                        linkTarget.canonicalFile.path.startsWith(base.path + File.separator)
                    ) {
                        linkTarget.copyTo(outFile, overwrite = true)
                    }
                }
                else -> {
                    // Unknown type, skip data
                }
            }

            // Skip data blocks for non-file entries that we didn't consume above
            if (typeFlag != '0' && typeFlag != '\u0000' && size > 0) {
                val blocks = (size + 511) / 512 * 512
                skipFully(input, blocks)
            }
        }
        // Drain to EOF: for a .tar.gz this forces GZIPInputStream to verify
        // its CRC/length trailer, so a gzip stream truncated after the tar
        // end-of-archive marker still fails instead of installing silently.
        val drain = ByteArray(8192)
        while (input.read(drain) >= 0) { /* discard */ }
        return entries
    }

    internal fun extractString(header: ByteArray, offset: Int, length: Int): String {
        val end = minOf(offset + length, header.size)
        var actualEnd = offset
        for (i in offset until end) {
            if (header[i] == 0.toByte()) break
            actualEnd = i + 1
        }
        return String(header, offset, actualEnd - offset, Charset.forName("UTF-8"))
    }

    internal fun readFully(input: InputStream, buf: ByteArray): Int {
        var offset = 0
        while (offset < buf.size) {
            val n = input.read(buf, offset, buf.size - offset)
            if (n < 0) return offset
            offset += n
        }
        return offset
    }

    internal fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val toRead = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, toRead)
            if (n < 0) {
                throw java.io.IOException("Truncated tar archive: EOF with $remaining bytes left to skip")
            }
            if (n == 0) continue
            remaining -= n
        }
    }

    /**
     * InputStream wrapper that reports cumulative bytes read as a 0..1 fraction.
     * Throttles updates so each +1% bump emits at most once. Designed to wrap
     * the asset stream (not the gzip stream) so progress is monotonic against
     * a size we can cheaply know up front.
     */
    private class ProgressInputStream(
        inner: InputStream,
        private val total: Long,
        private val onProgress: (Float) -> Unit,
    ) : FilterInputStream(inner) {
        private var read: Long = 0
        private var lastReportedPercent: Int = -1

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) { read += 1; publish() }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) { read += n; publish() }
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) { read += skipped; publish() }
            return skipped
        }

        private fun publish() {
            if (total <= 0) return
            val pct = ((read * 100) / total).toInt().coerceIn(0, 99)
            if (pct != lastReportedPercent) {
                lastReportedPercent = pct
                onProgress(pct / 100f)
            }
        }
    }

    companion object {
        private const val TAG = "RootfsManager"

        /**
         * resolv.conf in Auto mode: the network's search domains and servers,
         * or the public fallback when it has none. Pure, for the unit test.
         */
        internal fun autoResolvConf(domains: String?, servers: List<String>): String = buildString {
            if (!domains.isNullOrBlank()) append("search $domains\n")
            if (servers.isEmpty()) {
                append("nameserver 8.8.8.8\n")
                append("nameserver 8.8.4.4\n")
            } else {
                for (server in servers) append("nameserver $server\n")
            }
        }

        /** [T-git-createobject-rename] Apply [migrateGitConfigText] to [file] in place; 0 when it is absent. */
        internal fun migrateGitConfigFile(file: File): Int {
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return 0
            return try {
                val (migrated, removed) = migrateGitConfigText(file.readText())
                if (removed > 0) {
                    val tmp = File(file.parentFile, "${file.name}.minis-tmp")
                    if (Files.isSymbolicLink(tmp.toPath())) tmp.delete()
                    tmp.writeText(migrated)
                    if (!tmp.renameTo(file)) {
                        file.writeText(migrated)
                        tmp.delete()
                    }
                    Log.i(TAG, "[GitConfigMigration] removed $removed invalid core.createObject line(s) from /etc/gitconfig")
                }
                removed
            } catch (t: Throwable) {
                Log.w(TAG, "[GitConfigMigration] failed: ${t.message}")
                0
            }
        }

        /**
         * [T-git-createobject-rename] The /etc/gitconfig text with every
         * invalid `createObject` entry of a `[core]` section removed, and how
         * many lines went.
         *
         * - The section name and the key are matched case-insensitively, as
         *   Git does.
         * - The value is valid only if it is exactly `link` or `rename`: Git
         *   compares the value case-sensitively (anything else, a missing
         *   value included, is fatal).
         * - Quotes and trailing `#` / `;` comments are ignored when reading
         *   the value.
         * - Other sections, other keys, comments, blank lines and the line
         *   endings are kept as they are. An emptied `[core]` header is kept
         *   too (harmless).
         */
        internal fun migrateGitConfigText(text: String): Pair<String, Int> {
            val lines = text.split("\n")
            val out = ArrayList<String>(lines.size)
            var inCore = false
            var removed = 0
            val header = Regex("""^\s*\[\s*([A-Za-z0-9.-]+)(\s+"[^"]*")?\s*]\s*([#;].*)?$""")
            val entry = Regex("""^\s*createobject\s*(=(.*))?$""", RegexOption.IGNORE_CASE)
            for (line in lines) {
                val bare = line.removeSuffix("\r")
                val h = header.find(bare)
                if (h != null) {
                    inCore = h.groupValues[1].equals("core", ignoreCase = true) && h.groupValues[2].isEmpty()
                    out += line
                    continue
                }
                if (inCore) {
                    val e = entry.find(bare)
                    if (e != null && gitConfigValue(e.groupValues[2], e.groupValues[1].isNotEmpty()) !in VALID_CREATE_OBJECT) {
                        removed++
                        continue
                    }
                }
                out += line
            }
            return (if (removed == 0) text else out.joinToString("\n")) to removed
        }

        private val VALID_CREATE_OBJECT = setOf("link", "rename")

        /** A git-config value without quotes or a trailing comment; null when the key has no `=`. */
        private fun gitConfigValue(raw: String, hasEquals: Boolean): String? {
            if (!hasEquals) return null
            val sb = StringBuilder()
            var quoted = false
            for (c in raw) {
                when {
                    c == '"' -> quoted = !quoted
                    !quoted && (c == '#' || c == ';') -> break
                    else -> sb.append(c)
                }
            }
            return sb.toString().trim()
        }
        private const val ARCH = "aarch64"
        private const val ROOTFS_ASSET = "ubuntu-base.tar.gz"
        private const val ROOTFS_ASSET_TAR = "ubuntu-base.tar"
        private const val DISTRO = "ubuntu-noble"
        private const val PROOT_ASSET = "proot-aarch64"
        private const val DEFAULT_MOUNT_ASSET = "default_mount"
        private const val SDK_TOOLS_ASSET = "android-sdk-tools-aarch64.zip"
        private const val SDK_BUILD_TOOLS_REV = "35.0.2"

        /**
         * Android 14+ stores CAs in the conscrypt APEX; `/system/etc/security/cacerts`
         * is often present but empty. Scan in this order; skip empty dirs.
         */
        private val HOST_CA_DIRS = listOf(
            "/apex/com.android.conscrypt/cacerts",
            "/system/etc/security/cacerts",
            "/data/misc/user/0/cacerts-added",
            "/system/etc/security/cacerts_original",
        )

        /**
         * Rootfs paths whose contents must be executable. Matches iOS
         * RootfsManager.swift:199 byte-for-byte so the same overlay tree
         * produces identical file modes on both platforms.
         */
        private val BIN_DIR_PREFIXES = listOf(
            "/bin/",
            "/sbin/",
            "/usr/bin/",
            "/usr/sbin/",
            "/usr/local/bin/",
            "/usr/local/sbin/",
        )

        @Volatile
        private var instance: RootfsManager? = null

        fun getInstance(context: Context): RootfsManager {
            return instance ?: synchronized(this) {
                instance ?: RootfsManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
