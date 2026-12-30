package com.example.ui.screens.settings

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Print
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.config.UserPreferences
import com.example.core.export.BluetoothPrinterManager
import com.example.core.export.BluetoothPrinterState
import com.example.core.export.PrinterDeviceInfo
import com.example.ui.components.HisabNexaCard
import com.example.ui.components.StatusPillBadge
import com.example.ui.components.hisabBlueChipColors
import com.example.ui.theme.ErrorRed
import com.example.ui.theme.PrimaryBlue
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.launch

/**
 * Compact Settings overview row with a direct one-tap Connect/Disconnect button for the saved
 * Bluetooth POS printer, plus tap-to-open management screen.
 */
@Composable
fun BluetoothPrinterQuickRow(
    userPrefs: UserPreferences,
    isBn: Boolean,
    onOpenSettings: () -> Unit,
    onPrinterSaved: (name: String, address: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val printerState by BluetoothPrinterManager.state.collectAsState()

    val isConnected = printerState is BluetoothPrinterState.Connected || printerState is BluetoothPrinterState.Printing
    val isConnecting = printerState is BluetoothPrinterState.Connecting
    val hasSaved = userPrefs.printerAddress.isNotBlank()
    val connectedName = when (val st = printerState) {
        is BluetoothPrinterState.Connected -> st.name
        is BluetoothPrinterState.Printing -> st.name
        is BluetoothPrinterState.Connecting -> st.name
        else -> userPrefs.printerName
    }

    var pendingActionAfterPermission by remember { mutableStateOf(false) }

    fun triggerQuickConnect() {
        if (!BluetoothPrinterManager.isBluetoothSupported(context)) {
            Toast.makeText(
                context,
                if (isBn) "এই ফোনে ব্লুটুথ সাপোর্ট নেই" else "Bluetooth not supported on this device",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (!hasSaved) {
            onOpenSettings()
            return
        }
        scope.launch {
            val res = BluetoothPrinterManager.connect(
                context = context,
                name = userPrefs.printerName,
                address = userPrefs.printerAddress,
                isBn = isBn
            )
            if (res.isSuccess) {
                onPrinterSaved(userPrefs.printerName, userPrefs.printerAddress)
                Toast.makeText(
                    context,
                    if (isBn) "প্রিন্টার কানেক্ট হয়েছে ✓" else "Printer connected ✓",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                val errMsg = res.exceptionOrNull()?.localizedMessage
                    ?: if (isBn) "কানেক্ট করা যায়নি, প্রিন্টার লিস্ট থেকে নির্বাচন করুন" else "Could not connect, pick a printer"
                Toast.makeText(context, errMsg, Toast.LENGTH_SHORT).show()
                onOpenSettings()
            }
        }
    }

    val enableBtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            triggerQuickConnect()
        } else {
            Toast.makeText(
                context,
                if (isBn) "প্রিন্টার কানেক্ট করতে ব্লুটুথ চালু করুন" else "Turn on Bluetooth to connect printer",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants.values.all { it } || BluetoothPrinterManager.hasConnectPermission(context)
        if (granted && pendingActionAfterPermission) {
            pendingActionAfterPermission = false
            if (!BluetoothPrinterManager.isBluetoothEnabled(context)) {
                runCatching {
                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }.onFailure { onOpenSettings() }
            } else {
                triggerQuickConnect()
            }
        } else if (!granted) {
            pendingActionAfterPermission = false
            Toast.makeText(
                context,
                if (isBn) "ব্লুটুথ পারমিশন দিন" else "Please allow Bluetooth permission",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val iconTint = when {
        isConnected -> SuccessGreen
        isConnecting -> WarningAmber
        else -> Color(0xFF0284C7)
    }

    val subtitleText = when {
        isConnected -> if (isBn) "সংযুক্ত: ${connectedName.ifBlank { "POS প্রিন্টার" }} • অটো প্রিন্ট চালু"
            else "Connected: ${connectedName.ifBlank { "POS Printer" }} • Auto-print"
        isConnecting -> if (isBn) "কানেক্ট হচ্ছে..." else "Connecting..."
        hasSaved -> if (isBn) "সেভড: ${userPrefs.printerName.ifBlank { userPrefs.printerAddress }} • কানেক্টে চাপুন"
            else "Saved: ${userPrefs.printerName.ifBlank { userPrefs.printerAddress }} • Tap Connect"
        else -> if (isBn) "ব্লুটুথ বা POS প্রিন্টার কানেক্ট করুন" else "Connect Bluetooth or POS thermal printer"
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 68.dp)
                .clickable(onClick = onOpenSettings)
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("settings_row_bluetooth_printer"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(iconTint.copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isConnected) Icons.Rounded.BluetoothConnected else Icons.Rounded.Print,
                    contentDescription = if (isBn) "ব্লুটুথ প্রিন্টার" else "Bluetooth Printer",
                    tint = iconTint,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (isBn) "ব্লুটুথ / POS প্রিন্টার" else "Bluetooth / POS Printer",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isConnected) SuccessGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Button(
                onClick = {
                    when {
                        isConnected -> {
                            scope.launch {
                                BluetoothPrinterManager.disconnect()
                                Toast.makeText(
                                    context,
                                    if (isBn) "প্রিন্টার ডিসকানেক্ট হয়েছে" else "Printer disconnected",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                        isConnecting -> Unit
                        else -> {
                            val needed = BluetoothPrinterManager.requiredPermissions()
                            if (needed.isNotEmpty() && !BluetoothPrinterManager.hasConnectPermission(context)) {
                                pendingActionAfterPermission = true
                                permLauncher.launch(needed)
                            } else if (!BluetoothPrinterManager.isBluetoothEnabled(context)) {
                                runCatching {
                                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                }.onFailure { onOpenSettings() }
                            } else {
                                triggerQuickConnect()
                            }
                        }
                    }
                },
                enabled = !isConnecting,
                shape = RoundedCornerShape(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isConnected) SuccessGreen else PrimaryBlue,
                    contentColor = Color.White
                ),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("settings_printer_quick_connect_btn")
            ) {
                if (isConnecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                } else {
                    Text(
                        text = when {
                            isConnected -> if (isBn) "সংযুক্ত" else "Linked"
                            else -> if (isBn) "কানেক্ট" else "Connect"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1
                    )
                }
            }
        }
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
            modifier = Modifier.padding(start = 68.dp, end = 14.dp)
        )
    }
}

@Composable
fun BluetoothPrinterSettingsSection(
    userPrefs: UserPreferences,
    shopName: String,
    isBn: Boolean,
    onSavePrinter: (name: String, address: String) -> Unit,
    onClearPrinter: () -> Unit,
    onChangePaperWidth: (Int) -> Unit,
    onChangeAutoPrint: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val printerState by BluetoothPrinterManager.state.collectAsState()
    val discoveredDevices by BluetoothPrinterManager.discoveredDevices.collectAsState()
    val isScanning by BluetoothPrinterManager.isScanning.collectAsState()

    val btSupported = remember { BluetoothPrinterManager.isBluetoothSupported(context) }
    var hasPermissions by remember {
        mutableStateOf(
            BluetoothPrinterManager.hasConnectPermission(context) &&
                BluetoothPrinterManager.hasScanPermission(context)
        )
    }
    var btEnabled by remember { mutableStateOf(BluetoothPrinterManager.isBluetoothEnabled(context)) }
    var pairedDevices by remember { mutableStateOf<List<PrinterDeviceInfo>>(emptyList()) }
    var connectingAddress by remember { mutableStateOf("") }
    var isPrintingTest by remember { mutableStateOf(false) }

    fun refreshDevices(startScan: Boolean = false) {
        btEnabled = BluetoothPrinterManager.isBluetoothEnabled(context)
        hasPermissions = BluetoothPrinterManager.hasConnectPermission(context) &&
            BluetoothPrinterManager.hasScanPermission(context)
        if (hasPermissions && btEnabled) {
            pairedDevices = BluetoothPrinterManager.getPairedDevices(context)
            if (startScan) {
                BluetoothPrinterManager.startDiscovery(context)
            }
        } else {
            pairedDevices = emptyList()
        }
    }

    val enableBtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshDevices(startScan = true)
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasPermissions = BluetoothPrinterManager.hasConnectPermission(context) &&
            BluetoothPrinterManager.hasScanPermission(context)
        btEnabled = BluetoothPrinterManager.isBluetoothEnabled(context)
        if (hasPermissions) {
            if (!btEnabled) {
                runCatching {
                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }
            } else {
                refreshDevices(startScan = true)
            }
        } else {
            Toast.makeText(
                context,
                if (isBn) "ব্লুটুথ প্রিন্টার খুঁজতে পারমিশন দিন" else "Grant Bluetooth permission to find printers",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    LaunchedEffect(Unit) {
        refreshDevices(startScan = false)
    }

    DisposableEffect(Unit) {
        onDispose {
            BluetoothPrinterManager.stopDiscovery(context)
        }
    }

    val mergedDevices = remember(pairedDevices, discoveredDevices) {
        val map = LinkedHashMap<String, PrinterDeviceInfo>()
        pairedDevices.forEach { map[it.address.uppercase()] = it }
        discoveredDevices.forEach { dev ->
            val key = dev.address.uppercase()
            val prev = map[key]
            if (prev == null) {
                map[key] = dev
            } else {
                map[key] = prev.copy(
                    name = if (dev.name != dev.address) dev.name else prev.name,
                    isPaired = prev.isPaired || dev.isPaired,
                    isLikelyPrinter = prev.isLikelyPrinter || dev.isLikelyPrinter
                )
            }
        }
        map.values.sortedWith(
            compareByDescending<PrinterDeviceInfo> { it.address.equals(userPrefs.printerAddress, ignoreCase = true) }
                .thenByDescending { it.isPaired }
                .thenByDescending { it.isLikelyPrinter }
                .thenBy { it.name.lowercase() }
        )
    }

    val isConnected = printerState is BluetoothPrinterState.Connected || printerState is BluetoothPrinterState.Printing
    val isConnecting = printerState is BluetoothPrinterState.Connecting
    val hasSavedPrinter = userPrefs.printerAddress.isNotBlank()

    fun connectToDevice(name: String, address: String) {
        if (!hasPermissions) {
            val perms = BluetoothPrinterManager.requiredPermissions()
            if (perms.isNotEmpty()) permissionLauncher.launch(perms)
            return
        }
        if (!BluetoothPrinterManager.isBluetoothEnabled(context)) {
            runCatching {
                enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            }
            return
        }
        connectingAddress = address
        scope.launch {
            val res = BluetoothPrinterManager.connect(
                context = context,
                name = name,
                address = address,
                isBn = isBn
            )
            connectingAddress = ""
            if (res.isSuccess) {
                onSavePrinter(name, address)
                Toast.makeText(
                    context,
                    if (isBn) "প্রিন্টার সফলভাবে কানেক্ট হয়েছে ✓" else "Printer connected successfully ✓",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                val err = res.exceptionOrNull()?.localizedMessage
                    ?: if (isBn) "কানেক্ট করা যায়নি। প্রিন্টার চালু ও পেয়ার আছে কিনা দেখুন।" else "Could not connect to printer"
                Toast.makeText(context, err, Toast.LENGTH_LONG).show()
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Live Printer Connection Hero Card
        HisabNexaCard(modifier = Modifier.fillMaxWidth().testTag("bt_printer_status_card")) {
            val statusColor = when (printerState) {
                is BluetoothPrinterState.Connected, is BluetoothPrinterState.Printing -> SuccessGreen
                is BluetoothPrinterState.Connecting -> WarningAmber
                is BluetoothPrinterState.Error -> ErrorRed
                BluetoothPrinterState.Disconnected -> if (hasSavedPrinter) PrimaryBlue else MaterialTheme.colorScheme.onSurfaceVariant
            }
            val statusIcon = when (printerState) {
                is BluetoothPrinterState.Connected, is BluetoothPrinterState.Printing -> Icons.Rounded.BluetoothConnected
                is BluetoothPrinterState.Connecting -> Icons.Rounded.BluetoothSearching
                is BluetoothPrinterState.Error -> Icons.Rounded.BluetoothDisabled
                BluetoothPrinterState.Disconnected -> Icons.Rounded.Bluetooth
            }
            val statusBadge = when (printerState) {
                is BluetoothPrinterState.Connected -> if (isBn) "সংযুক্ত ✓" else "Connected ✓"
                is BluetoothPrinterState.Printing -> if (isBn) "প্রিন্ট হচ্ছে..." else "Printing..."
                is BluetoothPrinterState.Connecting -> if (isBn) "কানেক্ট হচ্ছে..." else "Connecting..."
                is BluetoothPrinterState.Error -> if (isBn) "বিচ্ছিন্ন" else "Error"
                BluetoothPrinterState.Disconnected -> if (hasSavedPrinter) {
                    if (isBn) "সেভ করা" else "Saved"
                } else {
                    if (isBn) "কানেক্ট নেই" else "Not Connected"
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(statusColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = statusIcon,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (hasSavedPrinter) userPrefs.printerName.ifBlank { userPrefs.printerAddress }
                                else if (isBn) "ব্লুটুথ / POS প্রিন্টার" else "Bluetooth / POS Printer",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        StatusPillBadge(label = statusBadge, color = statusColor)
                    }
                    Text(
                        text = when {
                            isConnected -> if (isBn) "অটো প্রিন্ট প্রস্তুত (${userPrefs.printerPaperWidthMm}মিমি)"
                                else "Ready for auto-print (${userPrefs.printerPaperWidthMm}mm)"
                            hasSavedPrinter -> "MAC: ${userPrefs.printerAddress}"
                            else -> if (isBn) "নিচ থেকে প্রিন্টার বেছে কানেক্ট করুন"
                                else "Select a printer below to connect"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (printerState is BluetoothPrinterState.Error) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = ErrorRed.copy(alpha = 0.08f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = (printerState as BluetoothPrinterState.Error).message,
                        style = MaterialTheme.typography.bodySmall,
                        color = ErrorRed,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (isConnected) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                BluetoothPrinterManager.disconnect()
                                Toast.makeText(
                                    context,
                                    if (isBn) "প্রিন্টার ডিসকানেক্ট হয়েছে" else "Printer disconnected",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, ErrorRed.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ErrorRed),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("bt_printer_disconnect_btn")
                    ) {
                        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isBn) "ডিসকানেক্ট" else "Disconnect", fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                } else {
                    Button(
                        onClick = {
                            when {
                                !btSupported -> Toast.makeText(
                                    context,
                                    if (isBn) "এই ডিভাইসে ব্লুটুথ নেই" else "Bluetooth not supported",
                                    Toast.LENGTH_SHORT
                                ).show()
                                !hasPermissions -> {
                                    val perms = BluetoothPrinterManager.requiredPermissions()
                                    if (perms.isNotEmpty()) permissionLauncher.launch(perms)
                                }
                                !btEnabled -> {
                                    runCatching {
                                        enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                    }
                                }
                                hasSavedPrinter -> connectToDevice(userPrefs.printerName, userPrefs.printerAddress)
                                else -> refreshDevices(startScan = true)
                            }
                        },
                        enabled = !isConnecting,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue, contentColor = Color.White),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("bt_printer_connect_btn")
                    ) {
                        if (isConnecting) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Rounded.Bluetooth, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = when {
                                    !hasPermissions -> if (isBn) "পারমিশন দিন" else "Allow Bluetooth"
                                    !btEnabled -> if (isBn) "ব্লুটুথ চালু করুন" else "Turn On Bluetooth"
                                    hasSavedPrinter -> if (isBn) "প্রিন্টার কানেক্ট" else "Connect Printer"
                                    else -> if (isBn) "প্রিন্টার খুঁজুন" else "Find Printers"
                                },
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1
                            )
                        }
                    }
                }

                if (hasSavedPrinter || isConnected) {
                    Button(
                        onClick = {
                            if (isPrintingTest) return@Button
                            isPrintingTest = true
                            scope.launch {
                                val res = BluetoothPrinterManager.printTestPage(
                                    context = context,
                                    shopName = shopName.ifBlank { "HisabNexa" },
                                    addressOverride = userPrefs.printerAddress,
                                    nameOverride = userPrefs.printerName,
                                    paperWidthMm = userPrefs.printerPaperWidthMm,
                                    isBn = isBn
                                )
                                isPrintingTest = false
                                if (res.isSuccess) {
                                    Toast.makeText(
                                        context,
                                        if (isBn) "টেস্ট প্রিন্ট সম্পন্ন ✓" else "Test print sent ✓",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    Toast.makeText(
                                        context,
                                        res.exceptionOrNull()?.localizedMessage
                                            ?: (if (isBn) "টেস্ট প্রিন্ট ব্যর্থ হয়েছে" else "Test print failed"),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        },
                        enabled = !isPrintingTest && !isConnecting,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isConnected) SuccessGreen else PrimaryBlue.copy(alpha = 0.14f),
                            contentColor = if (isConnected) Color.White else PrimaryBlue
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("bt_printer_test_print_btn")
                    ) {
                        if (isPrintingTest) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = if (isConnected) Color.White else PrimaryBlue,
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(Icons.Rounded.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isBn) "টেস্ট প্রিন্ট" else "Test Print", fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }
                }
            }

            if (hasSavedPrinter) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                BluetoothPrinterManager.disconnect()
                                onClearPrinter()
                                Toast.makeText(
                                    context,
                                    if (isBn) "সেভ করা প্রিন্টার সরানো হয়েছে" else "Saved printer removed",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("bt_printer_forget_btn")
                    ) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = null,
                            tint = ErrorRed,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (isBn) "প্রিন্টার রিমুভ করুন" else "Remove Printer",
                            style = MaterialTheme.typography.labelMedium,
                            color = ErrorRed,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // 2. Auto-Print & Paper Width Card
        HisabNexaCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (isBn) "অটো ব্লুটুথ প্রিন্ট" else "Auto Bluetooth Print",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (isBn) {
                            "চালু থাকলে প্রিন্ট বাটনে চাপলেই সরাসরি কানেক্টেড POS প্রিন্টারে অটোমেটিক প্রিন্ট হবে।"
                        } else {
                            "When enabled, tapping Print sends receipts directly to your connected POS printer."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = userPrefs.printerAutoPrint,
                    onCheckedChange = onChangeAutoPrint,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = PrimaryBlue
                    ),
                    modifier = Modifier.testTag("bt_printer_auto_print_switch")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = if (isBn) "থার্মাল পেপার সাইজ" else "Thermal Paper Width",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilterChip(
                    selected = userPrefs.printerPaperWidthMm == 58,
                    onClick = { onChangePaperWidth(58) },
                    label = { Text(if (isBn) "৫৮ মিমি (2\")" else "58mm (2\")", fontWeight = FontWeight.Bold) },
                    colors = hisabBlueChipColors(),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("bt_paper_58mm_chip")
                )
                FilterChip(
                    selected = userPrefs.printerPaperWidthMm == 80,
                    onClick = { onChangePaperWidth(80) },
                    label = { Text(if (isBn) "৮০ মিমি (3\")" else "80mm (3\")", fontWeight = FontWeight.Bold) },
                    colors = hisabBlueChipColors(),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("bt_paper_80mm_chip")
                )
            }
        }

        // 3. Available / Paired Printers List Card
        HisabNexaCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isBn) "ব্লুটুথ প্রিন্টার লিস্ট" else "Available Bluetooth Printers",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (isBn) "পেয়ার করা বা আশেপাশের প্রিন্টারে ট্যাপ করে কানেক্ট করুন"
                            else "Tap any paired or nearby printer to connect",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = {
                        when {
                            !hasPermissions -> {
                                val perms = BluetoothPrinterManager.requiredPermissions()
                                if (perms.isNotEmpty()) permissionLauncher.launch(perms)
                            }
                            !btEnabled -> {
                                runCatching {
                                    enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                }
                            }
                            else -> refreshDevices(startScan = true)
                        }
                    },
                    modifier = Modifier.testTag("bt_printer_scan_btn")
                ) {
                    if (isScanning) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = PrimaryBlue)
                    } else {
                        Icon(
                            Icons.Rounded.Refresh,
                            contentDescription = if (isBn) "স্ক্যান করুন" else "Scan Printers",
                            tint = PrimaryBlue
                        )
                    }
                }
            }

            if (isScanning) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = PrimaryBlue)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (isBn) "আশেপাশের ব্লুটুথ প্রিন্টার খোঁজা হচ্ছে..." else "Scanning nearby Bluetooth printers...",
                    style = MaterialTheme.typography.labelSmall,
                    color = PrimaryBlue,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            when {
                !btSupported -> {
                    Text(
                        text = if (isBn) "এই ডিভাইসে ব্লুটুথ হার্ডওয়্যার পাওয়া যায়নি।"
                            else "Bluetooth hardware is not available on this device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ErrorRed
                    )
                }
                !hasPermissions -> {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = PrimaryBlue.copy(alpha = 0.08f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (isBn) "প্রিন্টার খুঁজে পেতে এবং কানেক্ট করতে ব্লুটুথ পারমিশন দিন।"
                                    else "Grant Bluetooth permission to discover and connect printers.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Button(
                                onClick = {
                                    val perms = BluetoothPrinterManager.requiredPermissions()
                                    if (perms.isNotEmpty()) permissionLauncher.launch(perms)
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue, contentColor = Color.White),
                                modifier = Modifier.heightIn(min = 48.dp).testTag("bt_printer_grant_perm_btn")
                            ) {
                                Text(if (isBn) "পারমিশন দিন" else "Grant Permission", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                !btEnabled -> {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = WarningAmber.copy(alpha = 0.12f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (isBn) "ব্লুটুথ বন্ধ আছে। প্রিন্টার কানেক্ট করতে ব্লুটুথ চালু করুন।"
                                    else "Bluetooth is turned off. Turn it on to see printers.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Button(
                                onClick = {
                                    runCatching {
                                        enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = PrimaryBlue, contentColor = Color.White),
                                modifier = Modifier.heightIn(min = 48.dp).testTag("bt_printer_turn_on_btn")
                            ) {
                                Text(if (isBn) "ব্লুটুথ চালু করুন" else "Turn On Bluetooth", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                mergedDevices.isEmpty() -> {
                    Text(
                        text = if (isBn) {
                            "কোনো ব্লুটুথ প্রিন্টার পাওয়া যায়নি। আপনার প্রিন্টারটি চালু করে ফোনের Bluetooth Settings থেকে পেয়ার করুন অথবা উপরের Refresh বাটনে চাপুন।"
                        } else {
                            "No Bluetooth printers found. Turn on your printer, pair it in Phone Bluetooth Settings, or tap Refresh above."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        mergedDevices.forEach { dev ->
                            val isThisConnected = BluetoothPrinterManager.isConnectedTo(dev.address)
                            val isThisSaved = userPrefs.printerAddress.equals(dev.address, ignoreCase = true)
                            val isThisConnecting = connectingAddress.equals(dev.address, ignoreCase = true) ||
                                (printerState as? BluetoothPrinterState.Connecting)?.address?.equals(dev.address, ignoreCase = true) == true

                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = when {
                                    isThisConnected -> SuccessGreen.copy(alpha = 0.08f)
                                    isThisSaved -> PrimaryBlue.copy(alpha = 0.06f)
                                    else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                },
                                border = BorderStroke(
                                    width = if (isThisConnected || isThisSaved) 1.5.dp else 1.dp,
                                    color = when {
                                        isThisConnected -> SuccessGreen
                                        isThisSaved -> PrimaryBlue
                                        else -> MaterialTheme.colorScheme.outlineVariant
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable(enabled = !isThisConnecting) {
                                        if (!isThisConnected) {
                                            connectToDevice(dev.name, dev.address)
                                        }
                                    }
                                    .testTag("bt_device_item_${dev.address.replace(":", "")}")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 60.dp)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(
                                                (if (isThisConnected) SuccessGreen else if (dev.isLikelyPrinter) PrimaryBlue else MaterialTheme.colorScheme.onSurfaceVariant)
                                                    .copy(alpha = 0.13f)
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = if (isThisConnected) Icons.Rounded.CheckCircle
                                                else if (dev.isLikelyPrinter) Icons.Rounded.Print
                                                else Icons.Rounded.Bluetooth,
                                            contentDescription = null,
                                            tint = if (isThisConnected) SuccessGreen
                                                else if (dev.isLikelyPrinter) PrimaryBlue
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = dev.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = buildString {
                                                append(dev.address)
                                                append(" • ")
                                                append(
                                                    if (dev.isPaired) (if (isBn) "পেয়ার্ড" else "Paired")
                                                    else (if (isBn) "কাছাকাছি" else "Nearby")
                                                )
                                                if (dev.isLikelyPrinter) {
                                                    append(" • ")
                                                    append(if (isBn) "POS প্রিন্টার" else "POS")
                                                }
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    when {
                                        isThisConnecting -> CircularProgressIndicator(
                                            modifier = Modifier.size(20.dp),
                                            strokeWidth = 2.dp,
                                            color = PrimaryBlue
                                        )
                                        isThisConnected -> StatusPillBadge(
                                            label = if (isBn) "সংযুক্ত ✓" else "Linked ✓",
                                            color = SuccessGreen
                                        )
                                        else -> StatusPillBadge(
                                            label = if (isBn) "কানেক্ট" else "Connect",
                                            color = PrimaryBlue
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                        )
                    }.onFailure {
                        Toast.makeText(
                            context,
                            if (isBn) "ব্লুটুথ সেটিংস খোলা যায়নি" else "Could not open Bluetooth settings",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("bt_open_system_settings_btn")
            ) {
                Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (isBn) "নতুন প্রিন্টার পেয়ার করতে Bluetooth সেটিংস খুলুন" else "Open Phone Bluetooth Settings",
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
