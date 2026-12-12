package io.nekohasekai.sagernet.ui

import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.DateFormat
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isInvisible
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.databinding.LayoutAssetItemBinding
import io.nekohasekai.sagernet.databinding.LayoutAssetsBinding
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.security.AssetImportPolicy
import io.nekohasekai.sagernet.utils.atomicReplaceFile
import io.nekohasekai.sagernet.utils.posixAtomicRename
import io.nekohasekai.sagernet.widget.UndoSnackbarManager
import libcore.Libcore
import moe.matsuri.nb4a.utils.Util
import java.io.File
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job

class AssetsActivity : ThemedActivity() {

    lateinit var adapter: AssetAdapter
    lateinit var layout: LayoutAssetsBinding
    lateinit var undoManager: UndoSnackbarManager<File>
    private val pendingDeleteJobs = CopyOnWriteArrayList<Job>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val binding = LayoutAssetsBinding.inflate(layoutInflater)
        layout = binding
        setContentView(binding.root)

        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setTitle(R.string.route_assets)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        binding.recyclerView.layoutManager = FixedLinearLayoutManager(binding.recyclerView)
        adapter = AssetAdapter()
        binding.recyclerView.adapter = adapter

        binding.refreshLayout.setOnRefreshListener {
            adapter.reloadAssets()
            binding.refreshLayout.isRefreshing = false
        }
        binding.refreshLayout.setColorSchemeColors(getColorAttr(R.attr.primaryOrTextPrimary))

        undoManager = UndoSnackbarManager(this, adapter)

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            0, ItemTouchHelper.START
        ) {

            override fun getSwipeDirs(
                recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder
            ): Int {
                val index = viewHolder.bindingAdapterPosition
                if (index < 2) return 0
                return super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                if (index == RecyclerView.NO_POSITION) return
                val targetFile = (viewHolder as AssetHolder).file
                adapter.markPendingUndoDelete(targetFile)
                adapter.remove(index)
                undoManager.remove(index to targetFile)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ) = false

        }).attachToRecyclerView(binding.recyclerView)
    }

    override fun snackbarInternal(text: CharSequence): Snackbar {
        return Snackbar.make(layout.coordinator, text, Snackbar.LENGTH_LONG)
    }

    val assetNames = arrayOf("geoip.db", "geosite.db")

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.import_asset_menu, menu)
        return true
    }

    val importFile = registerForActivityResult(ActivityResultContracts.GetContent()) { file ->
        if (file != null) {
            val fileName = runCatching {
                contentResolver.query(file, null, null, null, null)?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
                }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: (file.lastPathSegment ?: "")
                .substringAfterLast('/')
                .substringAfter(':')

            if (!fileName.endsWith(".db")) {
                alert(getString(R.string.route_not_asset, fileName)).show()
                return@registerForActivityResult
            }
            val filesDir = getExternalFilesDir(null) ?: filesDir

            // Security: confine the destination to filesDir (rejects "../", separators, etc.).
            val outFile = runCatching { AssetImportPolicy.destination(filesDir, fileName) }
                .getOrElse {
                    alert(getString(R.string.route_not_asset, fileName)).show()
                    return@registerForActivityResult
                }

            if (::undoManager.isInitialized) {
                undoManager.flush()
            }
            val deleteJobsSnapshot = pendingDeleteJobs.toList()

            runOnDefaultDispatcher {
                deleteJobsSnapshot.forEach { it.join() }
                runCatching {
                    val parent = outFile.parentFile ?: filesDir
                    parent.mkdirs()
                    val tmpFile = File.createTempFile("${outFile.name}.", ".tmp", parent)
                    try {
                        contentResolver.openInputStream(file)?.use { input ->
                            copyBoundedAssetStream(input, tmpFile, MAX_ASSET_IMPORT_BYTES)
                        } ?: error("Unable to open selected file")
                        if (tmpFile.length() == 0L) error("Imported asset file is empty")
                        validateImportedAssetFile(tmpFile)
                        posixAtomicRename(tmpFile, outFile)
                    } finally {
                        if (tmpFile.exists()) tmpFile.delete()
                    }

                    atomicReplaceFile(
                        target = File(parent, outFile.nameWithoutExtension + ".version.txt"),
                        bytes = "Custom".toByteArray(Charsets.UTF_8),
                        ownerOnly = false,
                    )

                    resetAssetCache(outFile.name)
                    adapter.reloadAssets()
                    if (DataStore.serviceState.started) {
                        onMainDispatcher {
                            snackbar(R.string.need_reload)
                                .setAction(R.string.apply) { SagerNet.reloadService() }
                                .show()
                        }
                    }
                }.onFailure {
                    onMainDispatcher {
                        alert(it.readableMessage).tryToShow()
                    }
                }
            }

        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_import_file -> {
                startFilesForResult(importFile, "*/*")
                return true
            }
        }
        return false
    }

    inner class AssetAdapter : RecyclerView.Adapter<AssetHolder>(),
        UndoSnackbarManager.Interface<File> {

        val assets = ArrayList<File>()
        private val pendingUndoDeletePaths = java.util.Collections.synchronizedSet(HashSet<String>())

        fun markPendingUndoDelete(file: File) {
            pendingUndoDeletePaths.add(file.absolutePath)
        }

        init {
            reloadAssets()
        }

        /**
         * Scans asset files and replaces the RecyclerView dataset strictly on the Main thread
         * so background import/update completions cannot trigger concurrent dataset mutations.
         */
        fun reloadAssets() {
            val filesDir = getExternalFilesDir(null) ?: filesDir
            val pendingDeletes = synchronized(pendingUndoDeletePaths) { HashSet(pendingUndoDeletePaths) }
            val customFiles = filesDir.listFiles()
                ?.filter {
                    it.isFile &&
                        it.name.endsWith(".db") &&
                        it.name !in assetNames &&
                        it.absolutePath !in pendingDeletes
                }
                .orEmpty()
            val refreshedAssets = ArrayList<File>(customFiles.size + 2).apply {
                add(File(filesDir, "geoip.db"))
                add(File(filesDir, "geosite.db"))
                addAll(customFiles)
            }

            layout.refreshLayout.post {
                if (isFinishing || isDestroyed) return@post
                assets.clear()
                assets.addAll(refreshedAssets)
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AssetHolder {
            return AssetHolder(LayoutAssetItemBinding.inflate(layoutInflater, parent, false))
        }

        override fun onBindViewHolder(holder: AssetHolder, position: Int) {
            holder.bind(assets[position])
        }

        override fun getItemCount(): Int {
            return assets.size
        }

        fun remove(index: Int) {
            if (index !in assets.indices) return
            assets.removeAt(index)
            notifyItemRemoved(index)
        }

        override fun undo(actions: List<Pair<Int, File>>) {
            pendingUndoDeletePaths.removeAll(actions.map { it.second.absolutePath })
            for ((index, item) in actions) {
                if (assets.any { it.absolutePath == item.absolutePath }) continue
                val safeIndex = index.coerceIn(0, assets.size)
                assets.add(safeIndex, item)
                notifyItemInserted(safeIndex)
            }
        }

        override fun commit(actions: List<Pair<Int, File>>) {
            val filesToDelete = actions.map { it.second }
            val pathsToDelete = filesToDelete.map { it.absolutePath }
            val job = runOnDefaultDispatcher {
                try {
                    filesToDelete.forEach { assetFile ->
                        assetFile.deleteRecursively()
                        File(assetFile.parentFile, "${assetFile.nameWithoutExtension}.version.txt").delete()
                    }
                } finally {
                    pendingUndoDeletePaths.removeAll(pathsToDelete)
                }
            }
            pendingDeleteJobs.add(job)
            job.invokeOnCompletion { pendingDeleteJobs.remove(job) }
        }

    }

    val updating = AtomicInteger()
    private val downloadingAssets = java.util.Collections.synchronizedSet(HashSet<String>())

    inner class AssetHolder(val binding: LayoutAssetItemBinding) :
        RecyclerView.ViewHolder(binding.root) {
        lateinit var file: File

        fun bind(file: File) {
            this.file = file

            binding.assetName.text = file.name
            val versionFile = File(file.parentFile, "${file.nameWithoutExtension}.version.txt")

            val localVersion = if (file.isFile) {
                if (versionFile.isFile) {
                    try {
                        versionFile.readText().trim()
                    } catch (e: Throwable) {
                        snackbar(e.readableMessage).show()
                        "<unknown>"
                    }
                } else {
                    "Unknown-" + DateFormat.getDateFormat(app).format(Date(file.lastModified()))
                }
            } else {
                "<unknown>"
            }

            binding.assetStatus.text = getString(R.string.route_asset_status, localVersion)

            val isSupportedAsset = file.name in assetNames
            val isDownloading = file.name in downloadingAssets
            binding.rulesUpdate.isInvisible = !isSupportedAsset || isDownloading
            binding.subscriptionUpdateProgress.isInvisible = !isDownloading
            binding.rulesUpdate.setOnClickListener {
                // Atomically guard against concurrent duplicate downloads for the same asset file.
                if (!downloadingAssets.add(file.name)) return@setOnClickListener
                updating.incrementAndGet()
                layout.refreshLayout.isEnabled = false
                binding.subscriptionUpdateProgress.isInvisible = false
                binding.rulesUpdate.isInvisible = true
                runOnDefaultDispatcher {
                    try {
                        updateAsset(file, versionFile, localVersion)
                    } catch (e: Exception) {
                        onMainDispatcher {
                            if (!isFinishing && !isDestroyed) {
                                alert(e.readableMessage).tryToShow()
                            }
                        }
                    } finally {
                        downloadingAssets.remove(file.name)
                        val remaining = updating.decrementAndGet()
                        onMainDispatcher {
                            if (isFinishing || isDestroyed) return@onMainDispatcher
                            if (remaining <= 0) {
                                layout.refreshLayout.isEnabled = true
                            }
                            // Rebind via adapter instead of touching a potentially recycled ViewHolder.
                            adapter.notifyDataSetChanged()
                        }
                    }
                }
            }

        }

    }

    private val rulesProviders = listOf(
        RuleAssetsProvider(
            "SagerNet/sing-geoip",
            "SagerNet/sing-geosite",
        ),
        RuleAssetsProvider(
            "soffchen/sing-geoip",
            "soffchen/sing-geosite",
        ),
        RuleAssetsProvider(
            "MetaCubeX/meta-rules-dat",
            "MetaCubeX/meta-rules-dat",
        ),
        RuleAssetsProvider(
            "Chocolate4U/Iran-sing-box-rules"
        ),
        RuleAssetsProvider(
            "L11R/antizapret-sing-box-geo"
        ),
    )

    private fun resetAssetCache(fileName: String) {
        when (fileName) {
            "geoip.db" -> Libcore.resetGeoipCache()
            "geosite.db" -> Libcore.resetGeositeCache()
        }
    }

    suspend fun updateAsset(file: File, versionFile: File, localVersion: String) {
        val fileName = file.name

        val ruleProvider = rulesProviders.getOrElse(DataStore.rulesProvider) { rulesProviders[0] }
        val repo = ruleProvider.repoByFileName[fileName]
            ?: error("Unsupported asset: $fileName")

        val client = Libcore.newHttpClient().apply {
            modernTLS()
            keepAlive()
            if (DataStore.serviceState.started) {
                forceSocks5(DataStore.mixedPort)
            }
        }

        val requestUa = "NekoPro/${io.nekohasekai.sagernet.BuildConfig.VERSION_NAME}"
        try {
            val resolvedAsset: ResolvedReleaseAsset = try {
                val apiPayload = try {
                    val apiResp = client.newRequest().apply {
                        setURL("https://api.github.com/repos/$repo/releases/latest")
                        setUserAgent(requestUa)
                        setHeader("Accept", "application/vnd.github+json")
                    }.execute()
                    try {
                        Util.getStringBox(apiResp.contentString)
                    } finally {
                        apiResp.close()
                    }
                } catch (latestErr: Exception) {
                    // Prerelease-only rule repositories (e.g. MetaCubeX/meta-rules-dat) return HTTP 404 on /releases/latest.
                    if (!AppUpdatePolicy.isHttpNotFoundError(latestErr)) throw latestErr
                    val listResp = client.newRequest().apply {
                        setURL("https://api.github.com/repos/$repo/releases?per_page=5")
                        setUserAgent(requestUa)
                        setHeader("Accept", "application/vnd.github+json")
                    }.execute()
                    try {
                        Util.getStringBox(listResp.contentString)
                    } finally {
                        listResp.close()
                    }
                }
                AppUpdatePolicy.parseReleaseAssetFromApiPayload(apiPayload, fileName)
            } catch (apiErr: Exception) {
                if (!AppUpdatePolicy.isGitHubApiRateLimitedError(apiErr)) throw apiErr
                val webResp = try {
                    client.newRequest().apply {
                        setURL("https://github.com/$repo/releases/latest")
                        setUserAgent(requestUa)
                        setHeader("Accept", "text/html")
                    }.execute()
                } catch (webLatestErr: Exception) {
                    if (!AppUpdatePolicy.isHttpNotFoundError(webLatestErr)) throw webLatestErr
                    client.newRequest().apply {
                        setURL("https://github.com/$repo/releases")
                        setUserAgent(requestUa)
                        setHeader("Accept", "text/html")
                    }.execute()
                }
                val finalUrl = Util.getStringBox(webResp.getFinalURL())
                val htmlSnippet = runCatching {
                    String(webResp.getContentWithLimit(131072L), Charsets.UTF_8)
                }.getOrNull()
                webResp.close()
                val tag = AppUpdatePolicy.extractReleaseTagForRepo(repo, finalUrl, htmlSnippet)
                    ?: throw apiErr
                val effectiveVer = if (tag.equals("latest", ignoreCase = true)) {
                    // Rolling tag without API timestamp: always download and stamp current UTC compact timestamp.
                    val utcFmt = java.text.SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    utcFmt.format(Date())
                } else {
                    tag
                }
                ResolvedReleaseAsset(
                    tagName = tag,
                    effectiveVersion = effectiveVer,
                    browserDownloadUrl = AppUpdatePolicy.buildDirectReleaseAssetDownloadUrl(repo, tag, fileName),
                    checksumDownloadUrl = AppUpdatePolicy.buildDirectReleaseAssetDownloadUrl(repo, tag, "$fileName.sha256sum"),
                    checksumRequired = false,
                )
            }

            if (resolvedAsset.effectiveVersion.isNotEmpty() &&
                !resolvedAsset.tagName.equals("latest", ignoreCase = true).and(!resolvedAsset.effectiveVersion.all { it.isDigit() }) &&
                resolvedAsset.effectiveVersion == localVersion
            ) {
                onMainDispatcher {
                    if (!isFinishing && !isDestroyed) {
                        snackbar(R.string.route_asset_no_update).show()
                    }
                }
                return
            }

            require(AppUpdatePolicy.isAllowedAssetDownloadUrl(resolvedAsset.browserDownloadUrl)) {
                "Untrusted asset download URL rejected"
            }

            val expectedSha256 = AppUpdatePolicy.resolveExpectedSha256FromSidecar(
                checksumDownloadUrl = resolvedAsset.checksumDownloadUrl,
                checksumRequired = resolvedAsset.checksumRequired,
                expectedFileName = fileName,
            ) { sumUrl ->
                val sumResp = client.newRequest().apply {
                    setURL(sumUrl)
                    setUserAgent(requestUa)
                }.execute()
                try {
                    String(sumResp.getContentWithLimit(4096L), Charsets.UTF_8)
                } finally {
                    sumResp.close()
                }
            }

            val response = client.newRequest().apply {
                setURL(resolvedAsset.browserDownloadUrl)
                setUserAgent(requestUa)
            }.execute()

            val parentDir = file.parentFile ?: (getExternalFilesDir(null) ?: filesDir)
            parentDir.mkdirs()
            val cacheFile = File.createTempFile("${file.name}.", ".tmp", parentDir)
            try {
                response.writeToWithLimit(cacheFile.canonicalPath, MAX_ASSET_IMPORT_BYTES)
                val minBytes = if (fileName.endsWith(".xz")) 64L else 1024L
                if (cacheFile.length() < minBytes) {
                    error("Downloaded $fileName is unexpectedly small (${cacheFile.length()} bytes)")
                }
                if (expectedSha256 != null) {
                    val actualSha256 = computeFileSha256Hex(cacheFile)
                    if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
                        error("SHA-256 mismatch for downloaded $fileName (expected $expectedSha256, got $actualSha256)")
                    }
                }

                if (fileName.endsWith(".xz")) {
                    val extractedFile = File.createTempFile("${file.name}.", ".db.tmp", parentDir)
                    try {
                        Libcore.unxz(cacheFile.absolutePath, extractedFile.absolutePath)
                        if (extractedFile.length() < 1024L) {
                            error("Extracted $fileName is unexpectedly small (${extractedFile.length()} bytes)")
                        }
                        validateImportedAssetFile(extractedFile)
                        posixAtomicRename(extractedFile, file)
                    } finally {
                        if (extractedFile.exists()) extractedFile.delete()
                    }
                } else {
                    validateImportedAssetFile(cacheFile)
                    posixAtomicRename(cacheFile, file)
                }
            } finally {
                if (cacheFile.exists()) cacheFile.delete()
            }

            if (resolvedAsset.effectiveVersion.isNotEmpty()) {
                atomicReplaceFile(
                    target = versionFile,
                    bytes = resolvedAsset.effectiveVersion.toByteArray(Charsets.UTF_8),
                    ownerOnly = false,
                )
            }

            resetAssetCache(fileName)
            adapter.reloadAssets()

            onMainDispatcher {
                if (!isFinishing && !isDestroyed) {
                    val bar = snackbar(R.string.route_asset_updated)
                    if (DataStore.serviceState.started) {
                        bar.setAction(R.string.apply) { SagerNet.reloadService() }
                    }
                    bar.show()
                }
            }
        } finally {
            client.close()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onBackPressed() {
        finish()
    }

    override fun onResume() {
        super.onResume()

        if (::adapter.isInitialized) {
            adapter.reloadAssets()
        }
    }

    override fun onDestroy() {
        if (::undoManager.isInitialized) {
            undoManager.flush()
        }
        super.onDestroy()
    }

    private data class RuleAssetsProvider(
        val repoByFileName: Map<String, String>
    ) {
        constructor(
            geoipRepo: String,
            geositeRepo: String = geoipRepo,
        ) : this(
            mapOf(
                "geoip.db" to geoipRepo,
                "geosite.db" to geositeRepo,
            )
        )
    }

    companion object {
        internal const val MAX_ASSET_IMPORT_BYTES = 64L * 1024L * 1024L
    }
}

private val SQLITE_HEADER_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
private val MAXMIND_METADATA_MARKER = byteArrayOf(
    0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(),
    'M'.code.toByte(), 'a'.code.toByte(), 'x'.code.toByte(),
    'M'.code.toByte(), 'i'.code.toByte(), 'n'.code.toByte(), 'd'.code.toByte(),
    '.'.code.toByte(), 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
)

internal fun copyBoundedAssetStream(
    input: java.io.InputStream,
    target: File,
    maxBytes: Long = AssetsActivity.MAX_ASSET_IMPORT_BYTES,
): Long {
    var total = 0L
    val buffer = ByteArray(16 * 1024)
    target.outputStream().use { out ->
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n == 0) continue
            total += n.toLong()
            if (total > maxBytes) {
                throw IllegalArgumentException("Imported asset exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)")
            }
            out.write(buffer, 0, n)
        }
    }
    return total
}

private fun readUvarintFromBytes(bytes: ByteArray, offset: Int): Pair<Long, Int>? {
    var result = 0L
    var shift = 0
    var i = offset
    while (i < bytes.size && shift < 64) {
        val b = bytes[i].toInt() and 0xFF
        result = result or ((b and 0x7F).toLong() shl shift)
        i++
        if ((b and 0x80) == 0) return result to i
        shift += 7
    }
    return null
}

private fun isValidSingBoxGeositeHeader(header: ByteArray, fileLength: Long): Boolean {
    if (header.size < 6 || header[0].toInt() != 0) return false
    val (entryCount, afterCount) = readUvarintFromBytes(header, 1) ?: return false
    if (entryCount !in 1L..200_000L) return false
    val (codeLen, afterCodeLen) = readUvarintFromBytes(header, afterCount) ?: return false
    if (codeLen !in 1L..128L) return false
    val codeEnd = afterCodeLen + codeLen.toInt()
    if (codeEnd > header.size) return false
    for (idx in afterCodeLen until codeEnd) {
        val ch = header[idx].toInt() and 0xFF
        if (ch < 0x21 || ch > 0x7E) return false
    }
    val (codeIndex, afterIndex) = readUvarintFromBytes(header, codeEnd) ?: return false
    val (codeLength, _) = readUvarintFromBytes(header, afterIndex) ?: return false
    return codeIndex >= 0L && codeIndex <= fileLength && codeLength in 0L..10_000_000L
}

private fun containsSubarray(haystack: ByteArray, length: Int, needle: ByteArray): Boolean {
    if (needle.isEmpty() || length < needle.size) return false
    outer@ for (i in 0..(length - needle.size)) {
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) continue@outer
        }
        return true
    }
    return false
}

/**
 * Validates that an imported `.db` asset matches a supported binary database/rule-set structure:
 * SQLite 3, sing-box SRS rule-set, MaxMind DB (`geoip.db`), or sing-box GeoSite (`geosite.db`).
 */
internal fun validateImportedAssetFile(file: File) {
    val length = file.length()
    require(length >= 16L) { "Imported asset file is too small or corrupted" }

    val head = ByteArray(minOf(length, 512L).toInt())
    java.io.RandomAccessFile(file, "r").use { raf ->
        raf.readFully(head)
        // 1. SQLite 3 magic ("SQLite format 3\0")
        if (head.size >= SQLITE_HEADER_MAGIC.size &&
            SQLITE_HEADER_MAGIC.indices.all { head[it] == SQLITE_HEADER_MAGIC[it] }
        ) {
            return
        }
        // 2. sing-box binary rule-set (SRS magic + supported version 1..3)
        if (head[0] == 'S'.code.toByte() &&
            head[1] == 'R'.code.toByte() &&
            head[2] == 'S'.code.toByte() &&
            (head[3].toInt() and 0xFF) in 1..3
        ) {
            return
        }
        // 3. sing-box GeoSite DB (version 0 + valid entry metadata header)
        if (isValidSingBoxGeositeHeader(head, length)) {
            return
        }
        // 4. MaxMind DB (geoip.db trailing metadata marker within last 128 KiB)
        val tailLen = minOf(length, 128L * 1024L).toInt()
        val tail = ByteArray(tailLen)
        raf.seek(length - tailLen)
        raf.readFully(tail)
        if (containsSubarray(tail, tailLen, MAXMIND_METADATA_MARKER)) {
            return
        }
    }
    throw IllegalArgumentException("Unrecognized or invalid asset database format")
}

internal fun computeFileSha256Hex(file: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(16 * 1024)
    file.inputStream().use { input ->
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            if (n > 0) digest.update(buffer, 0, n)
        }
    }
    val bytes = digest.digest()
    val hexChars = "0123456789abcdef"
    val out = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        out[i * 2] = hexChars[v ushr 4]
        out[i * 2 + 1] = hexChars[v and 0x0F]
    }
    return String(out)
}
