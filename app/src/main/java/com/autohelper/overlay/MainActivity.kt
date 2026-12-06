package com.autohelper.overlay

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.io.FileOutputStream
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private var refresh by mutableStateOf(0)

    private val captureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == Activity.RESULT_OK && data != null) {
                val i = Intent(this, FloatingControlService::class.java)
                    .putExtra(FloatingControlService.EXTRA_RESULT_CODE, res.resultCode)
                    .putExtra(FloatingControlService.EXTRA_DATA, data)
                ContextCompat.startForegroundService(this, i)
                Handler(Looper.getMainLooper()).postDelayed({ refresh++ }, 900)
            } else {
                Toast.makeText(this, "Captura de tela não autorizada", Toast.LENGTH_SHORT).show()
            }
            refresh++
        }

    private val templatePicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) saveTemplate(uri)
        }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SetupScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh++
    }

    // ------------------------------------------------------------ helpers

    private fun isOverlayGranted(): Boolean = Settings.canDrawOverlays(this)

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val me = ComponentName(this, AutoClickAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun requestCapture() {
        if (!isOverlayGranted()) {
            Toast.makeText(this, "Conceda primeiro a permissão de sobreposição", Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun saveTemplate(uri: Uri) {
        try {
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            if (bmp == null) {
                Toast.makeText(this, "Imagem inválida", Toast.LENGTH_SHORT).show()
                return
            }
            FileOutputStream(Prefs.templateFile(this)).use {
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            Toast.makeText(this, "Template salvo", Toast.LENGTH_SHORT).show()
            refresh++
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao salvar template", Toast.LENGTH_SHORT).show()
        }
    }

    // ----------------------------------------------------------------- UI

    @Composable
    private fun SetupScreen() {
        val tick = refresh // força recomposição ao voltar das configurações
        val overlayOk = isOverlayGranted()
        val accOk = isAccessibilityEnabled()
        val capOk = FloatingControlService.running

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("AutoHelper Overlay", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(
                "Conceda as 3 permissões abaixo. Depois abra o jogo: o menu flutuante fica por cima.",
                fontSize = 14.sp
            )

            PermissionRow(
                title = "1. Sobreposição de tela",
                description = "Necessária para mostrar o menu flutuante sobre o jogo.",
                granted = overlayOk,
                buttonLabel = "Abrir configuração"
            ) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }

            PermissionRow(
                title = "2. Serviço de acessibilidade",
                description = "Necessário para fazer os toques automáticos sem root. " +
                    "Se aparecer \"Configuração restrita\": Info do app > menu ⋮ > Permitir configurações restritas.",
                granted = accOk,
                buttonLabel = "Abrir acessibilidade"
            ) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }

            PermissionRow(
                title = "3. Captura de tela",
                description = "Necessária para enxergar o botão x2. Ao conceder, o menu flutuante aparece.",
                granted = capOk,
                buttonLabel = "Conceder captura de tela"
            ) {
                requestCapture()
            }

            if (capOk) {
                OutlinedButton(onClick = {
                    startService(
                        Intent(this@MainActivity, FloatingControlService::class.java)
                            .setAction(FloatingControlService.ACTION_STOP)
                    )
                    Handler(Looper.getMainLooper()).postDelayed({ refresh++ }, 600)
                }) { Text("Parar e fechar o menu flutuante") }
            }

            // ----- Template
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("Imagem de referência (template)", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Escolha na galeria o print recortado do botão roxo \"x2\". " +
                            "Sem template, o app usa só a detecção por cor e formato.",
                        fontSize = 13.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    val bmp = remember(tick) {
                        val f = Prefs.templateFile(this@MainActivity)
                        if (f.exists()) BitmapFactory.decodeFile(f.path) else null
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "Template",
                                modifier = Modifier.size(80.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                        }
                        Button(onClick = { templatePicker.launch("image/*") }) {
                            Text(if (bmp != null) "Trocar template" else "Escolher template")
                        }
                    }
                }
            }

            // ----- Sensibilidade
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    var thr by remember { mutableStateOf(Prefs.threshold(this@MainActivity)) }
                    Text(
                        "Confiança mínima para clicar: ${(thr * 100).roundToInt()}%",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp
                    )
                    Slider(
                        value = thr,
                        onValueChange = { thr = it },
                        onValueChangeFinished = { Prefs.setThreshold(this@MainActivity, thr) },
                        valueRange = 0.5f..0.95f
                    )
                    Text(
                        "Padrão 80%. Se não clicar, baixe um pouco; se clicar em coisa errada, suba. " +
                            "O menu flutuante mostra a confiança atual enquanto está Ativo.",
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    granted: Boolean,
    buttonLabel: String,
    onClick: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (granted) "✅" else "❌", fontSize = 22.sp)
                Spacer(Modifier.width(10.dp))
                Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            }
            Spacer(Modifier.height(6.dp))
            Text(description, fontSize = 13.sp)
            if (!granted) {
                Spacer(Modifier.height(10.dp))
                Button(onClick = onClick) { Text(buttonLabel) }
            }
        }
    }
}
