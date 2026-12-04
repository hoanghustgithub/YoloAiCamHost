package com.tontonyuta.yoloaicam

import android.app.Activity
import android.app.AlertDialog
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * Shared 1-tap OTA Update UX with startup auto-check and visual ProgressBar,
 * usable in both Host (MainActivity) and User (ViewerActivity) modes.
 */
object UpdateDialogHelper {

    fun checkSilentlyOnStartup(activity: Activity, updater: AppUpdater) {
        updater.checkUpdateMetadata(
            onAvailable = { remote ->
                if (activity.isFinishing || activity.isDestroyed) return@checkUpdateMetadata
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    AlertDialog.Builder(activity)
                        .setTitle("Có bản cập nhật mới v${remote.versionName}")
                        .setMessage("Phát hiện phiên bản mới (code ${remote.versionCode}). Bạn có muốn tải và cài đặt ngay không?")
                        .setPositiveButton("Cập nhật ngay") { _, _ ->
                            startDownloadWithProgress(activity, updater, forceDownload = false)
                        }
                        .setNegativeButton("Để sau", null)
                        .show()
                }
            },
            onUpToDate = { _, _ -> },
            onError = { _ -> }
        )
    }

    fun showUpdateDialog(activity: Activity, updater: AppUpdater) {
        val (localCode, localName) = updater.getCurrentVersion()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        val tvInfo = TextView(activity).apply {
            text = "Phiên bản hiện tại: v$localName (code $localCode)"
            setPadding(0, 0, 0, 12)
        }
        val etUrl = EditText(activity).apply {
            hint = "Server URL (vd: http://192.168.1.77:8765)"
            setText(updater.getServerUrl())
        }
        container.addView(tvInfo)
        container.addView(etUrl)

        AlertDialog.Builder(activity)
            .setTitle("Cập nhật App (OTA)")
            .setView(container)
            .setPositiveButton("Kiểm tra & Cập nhật") { _, _ ->
                updater.saveServerUrl(etUrl.text.toString())
                startDownloadWithProgress(activity, updater, forceDownload = false)
            }
            .setNeutralButton("Tải lại bản này") { _, _ ->
                updater.saveServerUrl(etUrl.text.toString())
                startDownloadWithProgress(activity, updater, forceDownload = true)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun startDownloadWithProgress(
        activity: Activity,
        updater: AppUpdater,
        forceDownload: Boolean
    ) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 28, 40, 20)
        }
        val tvMsg = TextView(activity).apply {
            text = "Đang kết nối tới server OTA..."
            setPadding(0, 0, 0, 16)
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = true
        }
        box.addView(tvMsg)
        box.addView(progressBar)

        val dlg = AlertDialog.Builder(activity)
            .setTitle("Đang cập nhật...")
            .setView(box)
            .setCancelable(true)
            .create()
        dlg.show()

        updater.checkAndDownload(
            forceDownload = forceDownload,
            onProgress = { pct ->
                activity.runOnUiThread {
                    progressBar.isIndeterminate = false
                    progressBar.progress = pct
                }
            },
            onStatus = { msg ->
                activity.runOnUiThread {
                    tvMsg.text = msg
                    if (msg.startsWith("Đang ở bản mới nhất")) {
                        progressBar.isIndeterminate = false
                        progressBar.progress = 100
                        dlg.setTitle("Đã là bản mới nhất")
                    }
                }
            },
            onReadyToInstall = { apkFile ->
                activity.runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    Toast.makeText(activity, "Tải xong! Đang mở trình cài đặt...", Toast.LENGTH_SHORT).show()
                    updater.launchInstaller(apkFile)
                }
            },
            onError = { err ->
                activity.runOnUiThread {
                    if (dlg.isShowing) dlg.dismiss()
                    Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                }
            }
        )
    }
}
