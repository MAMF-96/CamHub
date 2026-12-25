package com.camhub.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.camhub.app.integration.camera.RingSignIn
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.presentation.CamHubViewModel
import com.camhub.app.ui.components.FilledTonalButton
import com.camhub.app.ui.components.GlassPanel
import com.camhub.app.ui.components.TextButton

/** Shows [url] in a browser of its own, without the cookies of an earlier visit. [onShown] hears every address that is. [onAddress] = true: this address is not opened. */
@Composable
expect fun SignInPage(url: String, modifier: Modifier, onShown: (String) -> Unit, onAddress: (String) -> Boolean)

/** What to know first, then Ring's own sign-in page. [old]: the account that has to sign in again. */
@Composable
internal fun RingDialog(vm: CamHubViewModel, old: IntegrationConfig?, arabic: Boolean, onDismiss: () -> Unit) {
    var signIn by remember { mutableStateOf<RingSignIn?>(null) }
    var page by remember(signIn) { mutableStateOf<String?>(null) }
    var end by remember(signIn) { mutableStateOf<String?>(null) }
    var shown by remember(signIn) { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(signIn) { page = signIn?.page() }
    LaunchedEffect(end) {
        val s = signIn ?: return@LaunchedEffect
        vm.addRing(s, end ?: return@LaunchedEffect, old?.id).onSuccess { onDismiss() }.onFailure { error = it.message ?: it::class.simpleName ?: "?"; signIn = null }
    }
    val s = signIn
    if (s == null) Dialog(onDismissRequest = onDismiss) {
        GlassPanel(Modifier.widthIn(max = 480.dp).fillMaxWidth(), opaque = true, contentPadding = 20.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (arabic) "تسجيل الدخول إلى Ring" else "Sign in to Ring", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    if (arabic) "تفتح صفحة Ring نفسها. لا يرى Cam Hub كلمة مرورك، بل يحصل على مفتاح يبقي هذا الهاتف مسجلاً."
                    else "Ring's own page opens. Cam Hub does not see your password; it gets a key that keeps this phone signed in.",
                )
                Text(
                    if (arabic) "تجريبي: لا تدعم Ring التطبيقات الأخرى رسمياً، وقد يتوقف هذا في أي وقت. لإنهائه أزل «Cam Hub» من الأجهزة المصرّح لها في تطبيق Ring."
                    else "Experimental: Ring does not officially support other apps, so this can stop working any day. To end it, remove “Cam Hub” from the authorized devices in the Ring app.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                    FilledTonalButton(onClick = { error = null; signIn = RingSignIn() }) { Text(if (arabic) "متابعة" else "Continue") }
                }
            }
        }
    } else Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    // Whose page this really is.
                    Text(shown, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = onDismiss) { Text(if (arabic) "إلغاء" else "Cancel") }
                }
                val p = page
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (p == null || end != null) CircularProgressIndicator()
                    else SignInPage(p, Modifier.fillMaxSize(), onShown = { shown = it.substringAfter("://").substringBefore('/').substringBefore('?') }) { a -> s.isEnd(a).also { if (it) end = a } }
                }
            }
        }
    }
}
