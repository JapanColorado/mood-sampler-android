package dev.russell.moodsampler.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.russell.moodsampler.appGraph
import dev.russell.moodsampler.data.bluetooth.BluetoothScanner
import dev.russell.moodsampler.data.location.LocationProvider

/** Whether a runtime permission is granted, plus a way to ask for it. */
class PermissionState(val granted: Boolean, val request: () -> Unit)

@Composable
fun rememberLocationPermission(): PermissionState {
    val provider = LocalContext.current.appGraph.locationProvider
    return rememberPermission(LocationProvider.PERMISSIONS, isGranted = provider::hasPermission)
}

/** "Nearby devices" (BLUETOOTH_SCAN), for company suggestions. */
@Composable
fun rememberBluetoothPermission(): PermissionState {
    val scanner = LocalContext.current.appGraph.bluetoothScanner
    return rememberPermission(BluetoothScanner.PERMISSIONS, isGranted = scanner::hasPermission)
}

/** Microphone (RECORD_AUDIO), for dictating a capture's narration. Dictation words its own refusal. */
@Composable
fun rememberMicrophonePermission(): PermissionState {
    val context = LocalContext.current
    return rememberPermission(arrayOf(Manifest.permission.RECORD_AUDIO), openSettings = null) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * Whether prompts can be posted. Android 13+ asks with a dialog; before that there is
 * only the app's notification switch in system settings, so asking opens it.
 */
@Composable
fun rememberNotificationPermission(): PermissionState {
    val context = LocalContext.current
    val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        emptyArray()
    }
    return rememberPermission(permissions, openSettings = ::openNotificationSettings) {
        NotificationManagerCompat.from(context).areNotificationsEnabled()
    }
}

fun openNotificationSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

private fun openAppSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

/**
 * Tracks a permission, re-checking on resume (the user may change it in system
 * settings) and after the request dialog closes.
 *
 * @param permissions empty when there is nothing to ask for at runtime: asking opens settings.
 * @param openSettings where the user can still grant it once Android has stopped showing the
 *   dialog; null leaves that case to the caller.
 */
@Composable
private fun rememberPermission(
    permissions: Array<String>,
    openSettings: ((Context) -> Unit)? = ::openAppSettings,
    isGranted: () -> Boolean,
): PermissionState {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(isGranted()) }
    LifecycleResumeEffect(Unit) {
        granted = isGranted()
        onPauseOrDispose { }
    }
    var askedAt by remember { mutableLongStateOf(0L) }
    var owedRationaleBefore by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = isGranted()
        // After two refusals Android answers "denied" by itself, with no dialog, and the button
        // would seem dead. That answer comes back faster than anyone could tap, with no rationale
        // owed before or after; a refusal the user just gave is slower or flips the rationale.
        // Only then go to system settings, the one place left to turn the permission on.
        val answeredInstantly = SystemClock.elapsedRealtime() - askedAt < INSTANT_DENIAL_MS
        if (!granted && openSettings != null && answeredInstantly &&
            !owedRationaleBefore && !context.owesRationale(permissions)
        ) {
            openSettings(context)
        }
    }
    return PermissionState(granted) {
        if (permissions.isEmpty()) {
            openSettings?.invoke(context)
        } else {
            askedAt = SystemClock.elapsedRealtime()
            owedRationaleBefore = context.owesRationale(permissions)
            launcher.launch(permissions)
        }
    }
}

private const val INSTANT_DENIAL_MS = 500L

private fun Context.owesRationale(permissions: Array<String>): Boolean {
    val activity = findActivity() ?: return false
    return permissions.any { ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
