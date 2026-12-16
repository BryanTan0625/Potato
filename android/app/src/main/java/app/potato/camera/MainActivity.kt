package app.potato.camera

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.potato.camera.ui.camera.CameraScreen
import app.potato.camera.ui.editor.ExposureEditorScreen
import app.potato.camera.ui.gallery.GalleryScreen
import app.potato.camera.ui.gallery.PhotoViewerScreen
import app.potato.camera.ui.theme.PotatoTheme
import app.potato.camera.ui.theme.ThemeMode

class MainActivity : ComponentActivity() {
    private val vm: CameraViewModel by viewModels()
    private var orientationListener: OrientationEventListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = ((orientation + 45) / 90 * 90) % 360
                vm.setDeviceOrientation(snapped)
            }
        }

        setContent {
            val settings by vm.settings.collectAsState()
            val systemDark = isSystemInDarkTheme()
            val isDark = when (settings.themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> systemDark
            }

            DisposableEffect(isDark) {
                val barStyle = if (isDark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
                window.decorView.setBackgroundColor(
                    if (isDark) 0xFF0E0D0C.toInt() else 0xFFFAFAFA.toInt()
                )
                onDispose {}
            }

            PotatoTheme(themeMode = settings.themeMode) {
                val colors = PotatoTheme.colors
                var hasPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                    )
                }
                val launcher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { granted -> hasPermission = granted }

                LaunchedEffect(Unit) {
                    if (!hasPermission) launcher.launch(Manifest.permission.CAMERA)
                }

                val photos by vm.photos.collectAsState()

                when (val current = vm.screen) {
                    AppScreen.Camera -> {
                        if (hasPermission) {
                            CameraScreen(vm)
                        } else {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(colors.background)
                                    .padding(32.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = "Potato",
                                    color = colors.onBackground,
                                    fontSize = 24.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "Camera access is required to shoot photos.",
                                    color = colors.muted,
                                    fontSize = 14.sp,
                                )
                                Spacer(Modifier.height(20.dp))
                                Button(
                                    onClick = { launcher.launch(Manifest.permission.CAMERA) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.accentFill,
                                        contentColor = colors.onAccentFill,
                                    ),
                                ) {
                                    Text("Grant Camera Access", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }

                    AppScreen.Gallery -> {
                        GalleryScreen(
                            photos = photos,
                            onBack = { vm.openCamera() },
                            onOpenPhoto = { vm.openViewer(it.id) },
                        )
                    }

                    is AppScreen.Viewer -> {
                        PhotoViewerScreen(
                            photos = photos,
                            initialPhotoId = current.photoId,
                            loadDisplayBitmap = { vm.repository.loadDisplayBitmap(it) },
                            onBack = { vm.openGallery() },
                            onEdit = { vm.openEditor(it.id) },
                            onDelete = { vm.deletePhoto(it) },
                        )
                    }

                    is AppScreen.Editor -> {
                        val target = photos.firstOrNull { it.id == current.photoId }
                        if (target != null) {
                            ExposureEditorScreen(
                                photo = target,
                                isSaving = vm.isSavingEdit,
                                onPrepareDepth = { vm.prepareDepthMapForEditor(it) },
                                onCancel = { vm.openViewer(target.id) },
                                onSave = { newEv, newFlash, depthPath ->
                                    vm.savePhotoEdit(target, newEv, newFlash, depthPath)
                                },
                            )
                        } else {
                            LaunchedEffect(Unit) { vm.openGallery() }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
    }

    override fun onPause() {
        orientationListener?.disable()
        super.onPause()
    }
}
