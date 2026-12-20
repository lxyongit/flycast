package com.flycast.emulator

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class LaunchActivity : AppCompatActivity() {

    companion object {
        private const val STORAGE_PERMISSION_REQUEST_CODE = 1001
        @JvmStatic
        fun hasGameToLaunch(intent: Intent?): Boolean {
            return !intent?.getStringExtra("gameFile").isNullOrBlank() ||
                (intent != null && intent.action == Intent.ACTION_VIEW && intent.data != null)
        }

        const val EXTRA_FORWARDED_BY_LAUNCH = "com.flycast.emulator.FORWARDED_BY_LAUNCH"
    }

    private var launchForwarded = false
    private var waitingForAllFilesAccess = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // RetroApp supplies a game path (or ACTION_VIEW URI). A bare launcher
        // intent must exit before requesting permissions or initializing the core.
        if (!hasGameToLaunch(intent)) {
            finish()
            return
        }
        CrashLogReporter.updateLaunchContext(
            intent,
            referrer?.toString(),
            callingPackage,
        )
        continueToPlayOrRequestPermission()
    }

    override fun onResume() {
        super.onResume()

        if (!waitingForAllFilesAccess || launchForwarded) {
            return
        }

        waitingForAllFilesAccess = false
        if (hasAllFilesAccess()) {
            launchPlayActivity()
        } else {
            finish()
        }
    }

    private fun continueToPlayOrRequestPermission() {
        if (launchForwarded) {
            return
        }

        if (needsAllFilesAccessPermission()) {
            requestAllFilesAccessPermission()
            return
        }

        if (requiresLegacyStoragePermission() && !hasStoragePermission()) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
                STORAGE_PERMISSION_REQUEST_CODE,
            )
            return
        }

        launchPlayActivity()
    }

    private fun needsAllFilesAccessPermission(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            requiresExternalStorageAccess() &&
            !hasAllFilesAccess()
    }

    private fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
    }

    private fun requiresExternalStorageAccess(): Boolean {
        val gameFile = intent?.getStringExtra("gameFile")
        val homeDir = intent?.getStringExtra("homeDir")
        return requiresBroadStorageAccess(gameFile) || requiresBroadStorageAccess(homeDir)
    }

    private fun requiresBroadStorageAccess(path: String?): Boolean {
        val normalized = path?.trim()?.removePrefix("file://")?.lowercase().orEmpty()
        if (normalized.isEmpty() || normalized.startsWith("content://")) {
            return false
        }

        return normalized.startsWith("/storage/") ||
            normalized.startsWith("/sdcard/") ||
            normalized.startsWith("storage/")
    }

    private fun requestAllFilesAccessPermission() {
        if (waitingForAllFilesAccess) {
            return
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.storage_permission_required_title)
            .setMessage(R.string.storage_permission_required_message)
            .setPositiveButton(R.string.OK) { _: DialogInterface, _: Int ->
                waitingForAllFilesAccess = true
                openAllFilesAccessSettings()
            }
            .setNegativeButton(R.string.exit) { _: DialogInterface, _: Int ->
                finish()
            }
            .setCancelable(false)
            .show()
    }

    private fun openAllFilesAccessSettings() {
        val packageUri = Uri.parse("package:$packageName")
        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = packageUri
        }

        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun requiresLegacyStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return Environment.isExternalStorageLegacy()
        }

        return true
    }

    private fun hasStoragePermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
    }

    private fun launchPlayActivity() {
        if (launchForwarded) {
            return
        }
        launchForwarded = true

        val sourceIntent = intent
        val playIntent = Intent(this, PlayActivity::class.java).apply {
            action = sourceIntent?.action
            data = sourceIntent?.data
            type = sourceIntent?.type
            clipData = sourceIntent?.clipData
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

            val grantFlags = sourceIntent?.flags?.and(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            ) ?: 0
            if (grantFlags != 0) {
                addFlags(grantFlags)
            }

            sourceIntent?.extras?.let(::putExtras)
            putExtra(EXTRA_FORWARDED_BY_LAUNCH, true)
        }

        startActivity(playIntent)
        finish()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode != STORAGE_PERMISSION_REQUEST_CODE) {
            return
        }

        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        if (granted) {
            launchPlayActivity()
        } else {
            finish()
        }
    }
}
