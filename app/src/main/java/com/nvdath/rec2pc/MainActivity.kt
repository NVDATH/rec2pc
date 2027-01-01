package com.nvdath.rec2pc

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Rec2PcScreen()
                }
            }
        }
    }
}

@Composable
fun Rec2PcScreen() {
    val context = LocalContext.current
    val view = LocalView.current
    var running by remember { mutableStateOf(SnoreMonitorService.isRunning.get()) }
    var statusText by remember { mutableStateOf(SnoreMonitorService.lastStatus) }
    var config by remember { mutableStateOf(ConfigLoader.load(context)) }

    LaunchedEffect(Unit) {
        while (true) {
            running = SnoreMonitorService.isRunning.get()
            statusText = SnoreMonitorService.lastStatus
            config = ConfigLoader.load(context) // ค่าอาจถูกเปลี่ยนจากคอม
            delay(1000)
        }
    }

    var pendingAction by rememberSaveable { mutableStateOf(SnoreMonitorService.ACTION_START) }

    fun startService(actionType: String) {
        val intent = Intent(context, SnoreMonitorService::class.java).apply {
            action = actionType
        }
        ContextCompat.startForegroundService(context, intent)
        if (actionType == SnoreMonitorService.ACTION_START) {
            running = true
            announce(view, "เริ่มระบบเฝ้าฟังเสียงกรนแล้ว")
        } else {
            announce(view, "กำลังทดสอบอัดเสียง ${config.recordSeconds} วินาที")
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val micGranted = perms[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            startService(pendingAction)
        } else {
            announce(view, "กรุณาอนุญาตสิทธิ์การใช้ไมโครโฟน")
        }
    }

    fun startWithPermissionCheck(actionType: String) {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val allGranted = needed.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            startService(actionType)
        } else {
            pendingAction = actionType
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "สถานะ: $statusText" + if (config.loadError) "\nconfig.json อ่านไม่ได้ ตรวจรูปแบบไฟล์" else "",
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            text = "เป้าหมาย PC: ${config.pcIp}:${config.pcPort}\nเวลาทำงาน: ${config.startHour}:00 - ${config.endHour}:00 น.",
            style = MaterialTheme.typography.bodyMedium
        )

        Button(
            onClick = {
                if (running) {
                    val intent = Intent(context, SnoreMonitorService::class.java).apply {
                        action = SnoreMonitorService.ACTION_STOP
                    }
                    context.startService(intent)
                    running = false
                    announce(view, "หยุดระบบเฝ้าฟังแล้ว")
                } else {
                    startWithPermissionCheck(SnoreMonitorService.ACTION_START)
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(80.dp)
        ) {
            Text(if (running) "หยุดเฝ้าฟังตามเวลา" else "เริ่มเฝ้าฟังตามเวลา")
        }

        OutlinedButton(
            onClick = { startWithPermissionCheck(SnoreMonitorService.ACTION_TEST_NOW) },
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
        ) {
            Text("ทดสอบอัดและส่งทันที (${config.recordSeconds} วิ)")
        }
    }
}

private fun announce(view: View, text: String) {
    view.announceForAccessibility(text)
}
