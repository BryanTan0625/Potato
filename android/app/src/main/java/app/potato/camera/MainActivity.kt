package app.potato.camera

import android.Manifest
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.CompositionLocalProvider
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
import app.potato.camera.ui.gallery.GalleryScreen
import app.potato.camera.ui.gallery.PhotoViewerScreen
import app.potato.camera.ui.orientation.LocalUiRotation
import app.potato.camera.ui.orientation.LocalUiTargetRotation
import app.potato.camera.ui.theme.PotatoTheme
import app.potato.camera.ui.theme.ThemeMode

class MainActivity : ComponentActivity() {
    private val vm: CameraViewModel by viewModels()
    private var orientationListener: OrientationEventListener? = null
    private var autoRotateObserver: ContentObserver? = null
    private var hasCameraPermission by mutableStateOf(false)

    private fun readSystemAutoRotate(): Boolean = runCatching {
        Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
    }.getOrDefault(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        hasCameraPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        vm.setAutoRotateEnabled(readSystemAutoRotate())
        autoRotateObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                vm.setAutoRotateEnabled(readSystemAutoRotate())
            }
        }

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                vm.onRawOrientationChanged(orientation)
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
                val animatedUiRotation by animateFloatAsState(
                    targetValue = vm.uiRotationDegrees,
                    animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                    label = "uiRotation",
                )
                CompositionLocalProvider(
                    LocalUiRotation provides animatedUiRotation,
                    LocalUiTargetRotation provides vm.uiRotationDegrees,
                ) {
                    val colors = PotatoTheme.colors
                    val launcher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) { granted -> hasCameraPermission = granted }

                    LaunchedEffect(Unit) {
                        if (!hasCameraPermission) launcher.launch(Manifest.permission.CAMERA)
                    }

                    val photos by vm.photos.collectAsState()

                    when (val current = vm.screen) {
                        AppScreen.Camera -> {
                            if (hasCameraPermission) {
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
                                onDeletePhotos = { vm.deletePhotos(it) },
                            )
                        }

                        is AppScreen.Viewer -> {
                            PhotoViewerScreen(
                                photos = photos,
                                initialPhotoId = current.photoId,
                                savingPhotoIds = vm.savingPhotoIds,
                                loadDisplayBitmap = { vm.repository.loadDisplayBitmap(it) },
                                onBack = { vm.openGallery() },
                                onAutoSaveEdits = { photo, newEv, newWb -> vm.autoSaveEdits(photo, newEv, newWb) },
                                onDelete = { vm.deletePhoto(it) },
                                onEnsureLocationResolved = { vm.ensurePhotoLocationResolved(it) },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hasCameraPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        vm.setAutoRotateEnabled(readSystemAutoRotate())
        autoRotateObserver?.let { obs ->
            runCatching {
                contentResolver.registerContentObserver(
                    Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION),
                    false,
                    obs,
                )
            }
        }
        orientationListener?.enable()
    }

    override fun onPause() {
        autoRotateObserver?.let { obs ->
            runCatching { contentResolver.unregisterContentObserver(obs) }
        }
        orientationListener?.disable()
        super.onPause()
    }
}
