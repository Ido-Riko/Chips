package com.chips.sleep

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class HealthPrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Text("CHIPS reads sleep sessions and stages from Health Connect only when you choose to import. Session times (start, end and source only, never stages) sync to your own CHIPS server for the weekly summary; they are not shared with any cloud provider unless you turn that on in Settings → AI context. You can remove the local copy in History → Sleep and revoke access in Health Connect settings. Gadgetbridge and Health Connect retain their own copies. Android backup may include app data according to your device's backup settings.", Modifier.padding(24.dp)) } }
    }
}
