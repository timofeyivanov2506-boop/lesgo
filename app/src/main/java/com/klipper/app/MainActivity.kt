package com.klipper.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.klipper.app.ui.Actions
import com.klipper.app.ui.KlipperScreen
import com.klipper.app.ui.KlipperTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
                .launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            KlipperTheme {
                val state = vm.state.collectAsStateWithLifecycle().value
                val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) {
                        runCatching {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        vm.setVideo(uri)
                    }
                }
                val bannerPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) vm.setBanner(uri)
                }
                KlipperScreen(
                    state,
                    Actions(
                        pickVideo = { picker.launch(arrayOf("video/*")) },
                        pickBanner = { bannerPicker.launch(arrayOf("image/*", "video/*")) },
                        removeBanner = vm::removeBanner,
                        setLink = vm::setLink,
                        start = vm::start,
                        cancel = vm::cancel,
                        settings = vm::updateSettings,
                        setTab = vm::setTab,
                        toggleSelect = vm::toggleSelect,
                        selectAll = vm::selectAll,
                        replaceSelected = vm::replaceSelected,
                        saveClip = vm::saveClip,
                        saveAll = vm::saveAll,
                        makeZip = vm::makeZip,
                        share = { uri, mime ->
                            startActivity(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND).apply {
                                        type = mime
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }, "Поделиться"
                                )
                            )
                        },
                        clearHistory = vm::clearHistory,
                        clearMessage = vm::clearMessage
                    )
                )
            }
        }
    }
}
