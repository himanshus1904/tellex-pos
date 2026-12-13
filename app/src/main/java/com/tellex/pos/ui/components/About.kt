package com.tellex.pos.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.tellex.pos.BuildConfig
import com.tellex.pos.R
import com.tellex.pos.core.Brand
import com.tellex.pos.core.L
import com.tellex.pos.device.Registration
import com.tellex.pos.ui.T
import com.tellex.pos.ui.theme.TxColors
import com.tellex.pos.ui.tr

/** The one-line legal notice shown at the foot of the sign-in and registration screens. */
@Composable
fun CopyrightLine(modifier: Modifier = Modifier) {
    Text(
        Brand.copyright(), modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        style = MaterialTheme.typography.labelSmall, color = TxColors.Muted, textAlign = TextAlign.Center,
    )
}

/** About DineX: the app version, the legal line and which outlet and device this is. No settings, nothing to change. */
@Composable
fun AboutDialog(reg: Registration?, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(L("About ${Brand.PRODUCT}", "डाइनएक्स के बारे में")), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Image(painterResource(R.drawable.dinex_logo), Brand.PRODUCT, Modifier.height(48.dp), contentScale = ContentScale.Fit)
                Text(tr(L("Version ${BuildConfig.VERSION_NAME}", "वर्शन ${BuildConfig.VERSION_NAME}")), style = MaterialTheme.typography.titleMedium)
                if (reg != null) Text(
                    listOf(reg.businessName, reg.outletName, reg.label).filter { it.isNotBlank() }.distinct().joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium, color = TxColors.Muted, textAlign = TextAlign.Center,
                )
                Text(Brand.copyright(), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = TxColors.Muted, textAlign = TextAlign.Center)
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr(T.close)) } },
    )
}
