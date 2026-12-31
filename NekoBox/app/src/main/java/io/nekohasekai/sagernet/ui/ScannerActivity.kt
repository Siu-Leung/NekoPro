package io.nekohasekai.sagernet.ui

import android.Manifest
import android.content.Intent
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import com.google.zxing.Result
import com.king.zxing.CameraScan
import com.king.zxing.DefaultCameraScan
import com.king.zxing.analyze.QRCodeAnalyzer
import com.king.zxing.util.CodeUtils
import com.king.zxing.util.LogUtils
import com.king.zxing.util.PermissionUtils
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.databinding.LayoutScannerBinding
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger


class ScannerActivity : ThemedActivity(),
    CameraScan.OnScanResultCallback {

    lateinit var binding: LayoutScannerBinding
    lateinit var cameraScan: CameraScan

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 25) {
            getSystemService<ShortcutManager>()?.reportShortcutUsed("scan")
        }
        binding = LayoutScannerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        // 二维码库
        initCameraScan()
        startCamera()
        binding.ivFlashlight.setOnClickListener { toggleTorchState() }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.scanner_menu, menu)
        return true
    }

    private fun decodeDownsampledBitmap(uri: Uri): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            ImageDecoder.decodeBitmap(
                ImageDecoder.createSource(contentResolver, uri)
            ) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
                val sampleSize = computeBitmapSampleSize(
                    info.size.width,
                    info.size.height,
                    MAX_QR_BITMAP_DIMENSION,
                )
                if (sampleSize > 1) {
                    decoder.setTargetSampleSize(sampleSize)
                }
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val openedBounds = contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
                true
            } ?: false
            if (!openedBounds || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeBitmapSampleSize(
                    bounds.outWidth,
                    bounds.outHeight,
                    MAX_QR_BITMAP_DIMENSION,
                )
                inMutable = true
            }
            contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, opts)
            }
        }
    }

    val importCodeFile = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        runOnDefaultDispatcher {
            try {
                uris.forEachTry { uri ->
                    val bitmap = decodeDownsampledBitmap(uri)
                        ?: throw IllegalArgumentException("Unable to decode image")
                    val result = try {
                        CodeUtils.parseCodeResult(bitmap)
                    } finally {
                        if (!bitmap.isRecycled) {
                            bitmap.recycle()
                        }
                    }
                    importScanResult(result)
                }
                onMainDispatcher {
                    finish()
                }
            } catch (e: Exception) {
                Logs.w(e)
                val safeMsg = moe.matsuri.nb4a.Protocols.sanitizeErrorMessage(e.readableMessage).let { msg ->
                    if (DataStore.hideNodeAddress) {
                        io.nekohasekai.sagernet.ipinfo.AddressRedactor.scrub(msg)
                    } else {
                        msg
                    }
                }
                onMainDispatcher {
                    Toast.makeText(app, safeMsg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return if (item.itemId == R.id.action_import_file) {
            startFilesForResult(importCodeFile, "image/*")
            true
        } else {
            super.onOptionsItemSelected(item)
        }
    }

    var finished = AtomicBoolean(false)
    var importedN = AtomicInteger(0)

    /**
     * 接收扫码结果回调
     * @param result 扫码结果
     * @return 返回true表示拦截，将不自动执行后续逻辑，为false表示不拦截，默认不拦截
     */
    override fun onScanResultCallback(result: Result?): Boolean {
        return onScanResultCallback(result, false)
    }

    private suspend fun importScanResult(result: Result?) {
        try {
            val text = result?.text ?: throw Exception("QR code not found")
            val results = RawUpdater.parseExternalImport(text)
            if (!results.isNullOrEmpty()) {
                val currentGroupId = DataStore.selectedGroupForImport()
                if (DataStore.selectedGroup != currentGroupId) {
                    DataStore.selectedGroup = currentGroupId
                }

                for (profile in results) {
                    ProfileManager.createProfile(currentGroupId, profile)
                    importedN.addAndGet(1)
                }
            } else {
                onMainDispatcher {
                    Toast.makeText(app, R.string.action_import_err, Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: SubscriptionFoundException) {
            onMainDispatcher {
                startActivity(Intent(this@ScannerActivity, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = e.link.toUri()
                })
            }
        } catch (e: Throwable) {
            Logs.w(e)
            val safeMsg = moe.matsuri.nb4a.Protocols.sanitizeErrorMessage(e.readableMessage).let { msg ->
                if (DataStore.hideNodeAddress) {
                    io.nekohasekai.sagernet.ipinfo.AddressRedactor.scrub(msg)
                } else {
                    msg
                }
            }
            onMainDispatcher {
                var text = getString(R.string.action_import_err)
                text += "\n" + safeMsg
                Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun onScanResultCallback(result: Result?, multi: Boolean): Boolean {
        if (!multi && finished.getAndSet(true)) return true
        runOnDefaultDispatcher {
            try {
                importScanResult(result)
            } finally {
                if (!multi) {
                    onMainDispatcher {
                        finish()
                    }
                }
            }
        }
        return true
    }

    /**
     * 初始化CameraScan
     */
    fun initCameraScan() {
        cameraScan = DefaultCameraScan(this, binding.previewView)
        cameraScan.setAnalyzer(QRCodeAnalyzer())
        cameraScan.setOnScanResultCallback(this)
        cameraScan.setNeedAutoZoom(true)
    }

    /**
     * 启动相机预览
     */
    fun startCamera() {
        if (PermissionUtils.checkPermission(this, Manifest.permission.CAMERA)) {
            cameraScan.startCamera()
        } else {
            LogUtils.d("checkPermissionResult != PERMISSION_GRANTED")
            PermissionUtils.requestPermission(
                this, Manifest.permission.CAMERA, CAMERA_PERMISSION_REQUEST_CODE
            )
        }
    }

    /**
     * 释放相机
     */
    private fun releaseCamera() {
        cameraScan.release()
    }

    /**
     * 切换闪光灯状态（开启/关闭）
     */
    protected fun toggleTorchState() {
        val isTorch = cameraScan.isTorchEnabled
        cameraScan.enableTorch(!isTorch)
        binding.ivFlashlight.isSelected = !isTorch
    }

    val CAMERA_PERMISSION_REQUEST_CODE = 0X86

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_REQUEST_CODE) {
            requestCameraPermissionResult(permissions, grantResults)
        }
    }

    /**
     * 请求Camera权限回调结果
     * @param permissions
     * @param grantResults
     */
    fun requestCameraPermissionResult(permissions: Array<String>, grantResults: IntArray) {
        if (PermissionUtils.requestPermissionsResult(
                Manifest.permission.CAMERA, permissions, grantResults
            )
        ) {
            startCamera()
        } else {
            // Keep ScannerActivity open so the toolbar gallery import action remains usable.
            Toast.makeText(this, R.string.action_import_file, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        releaseCamera()
        super.onDestroy()
        if (importedN.get() > 0) {
            var text = getString(R.string.action_import_msg)
            text += "\n" + importedN.get() + " profile(s)"
            Toast.makeText(app, text, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val MAX_QR_BITMAP_DIMENSION = 2048
    }
}

internal fun computeBitmapSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int = 2048,
): Int {
    if (width <= 0 || height <= 0 || maxDimension <= 0) return 1
    var sampleSize = 1
    var halfW = width
    var halfH = height
    while (halfW > maxDimension || halfH > maxDimension) {
        sampleSize *= 2
        halfW /= 2
        halfH /= 2
    }
    return sampleSize
}