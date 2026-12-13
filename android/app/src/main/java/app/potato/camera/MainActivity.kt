package app.potato.camera

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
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
import app.potato.camera.ui.theme.PotatoAmber
import app.potato.camera.ui.theme.PotatoBlack
import app.potato.camera.ui.theme.PotatoCream
import app.potato.camera.ui.theme.PotatoMuted
import app.potato.camera.ui.theme.PotatoTheme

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
            PotatoTheme {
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
                                    .background(PotatoBlack)
                                    .padding(32.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text("Potato", color = PotatoCream, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Camera access is required to shoot photos.",
                                    color = PotatoMuted,
                                    fontSize = 14.sp,
                                )
                                Spacer(Modifier.height(20.dp))
                                Button(
                                    onClick = { launcher.launch(Manifest.permission.CAMERA) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = PotatoAmber,
                                        contentColor = PotatoBlack,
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
                                onCancel = { vm.openViewer(target.id) },
                                onSave = { newEv -> vm.saveExposureEdit(target, newEv) },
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
