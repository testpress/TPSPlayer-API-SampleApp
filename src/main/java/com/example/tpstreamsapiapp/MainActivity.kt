package com.example.tpstreamsapiapp

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.tpstreamsapiapp.ui.theme.ExoPlayerAppTheme
import org.json.JSONArray
import java.io.BufferedReader

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ExoPlayerAppTheme(darkTheme = true, dynamicColor = false) {
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Color.Black
                ) { innerPadding ->
                    PlayerInputScreen(
                        modifier = Modifier.padding(innerPadding)
                    )
                }
            }
        }
    }
}

@Composable
fun PlayerInputScreen(modifier: Modifier = Modifier) {
    var selectedTabIndex by remember { mutableStateOf(0) }
    var orgCode by remember { mutableStateOf("") }
    var assetId by remember { mutableStateOf("") }
    var accessToken by remember { mutableStateOf("") }
    val context = LocalContext.current

    val demoAssets = remember {
        val json = context.resources.openRawResource(R.raw.demo_assets)
            .bufferedReader().use(BufferedReader::readText)
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            DemoAsset(
                title = obj.optString("title", "Untitled"),
                orgCode = obj.getString("org_code"),
                assetId = obj.getString("asset_id"),
                accessToken = obj.optString("access_token", ""),
                cloudfrontUrl = obj.optString("cloudfront_url", "").takeIf { it.isNotEmpty() },
                drm = obj.optBoolean("drm", false)
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(id = R.drawable.ic_launcher_foreground),
            contentDescription = "Logo",
            modifier = Modifier
                .height(80.dp)
                .padding(bottom = 16.dp)
        )
        Text(
            text = "TPStreams Player",
            style = MaterialTheme.typography.headlineLarge,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 32.dp)
        )

        TabRow(
            selectedTabIndex = selectedTabIndex,
            containerColor = Color.Transparent,
            contentColor = Color(0xFF6200EE),
            divider = {},
            indicator = { tabPositions ->
                TabRowDefaults.SecondaryIndicator(
                    Modifier.tabIndicatorOffset(tabPositions[selectedTabIndex]),
                    color = Color(0xFF6200EE)
                )
            },
            modifier = Modifier.padding(bottom = 24.dp)
        ) {
            Tab(
                selected = selectedTabIndex == 0,
                onClick = { selectedTabIndex = 0 },
                text = { Text("Custom", color = if (selectedTabIndex == 0) Color(0xFF6200EE) else Color.Gray) }
            )
            Tab(
                selected = selectedTabIndex == 1,
                onClick = { selectedTabIndex = 1 },
                text = { Text("Try demo", color = if (selectedTabIndex == 1) Color(0xFF6200EE) else Color.Gray) }
            )
        }

        if (selectedTabIndex == 0) {
            CustomFields(
                orgCode = orgCode,
                onOrgCodeChange = { orgCode = it },
                assetId = assetId,
                onAssetIdChange = { assetId = it },
                accessToken = accessToken,
                onAccessTokenChange = { accessToken = it },
                onPlay = {
                    if (orgCode.isNotEmpty() && assetId.isNotEmpty() && accessToken.isNotEmpty()) {
                        context.startActivity(Intent(context, PlayerActivity::class.java).apply {
                            putExtra("org_code", orgCode)
                            putExtra("asset_id", assetId)
                            putExtra("access_token", accessToken)
                        })
                    } else {
                        Toast.makeText(context, "Please fill all fields", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        } else {
            DemoList(
                modifier = Modifier.weight(1f),
                assets = demoAssets,
                onPlay = { asset ->
                    context.startActivity(Intent(context, PlayerActivity::class.java).apply {
                        putExtra("org_code", asset.orgCode)
                        putExtra("asset_id", asset.assetId)
                        putExtra("access_token", asset.accessToken)
                        asset.cloudfrontUrl?.let { putExtra("cloudfront_url", it) }
                        if (asset.drm) putExtra("drm", true)
                    })
                }
            )
        }
    }
}

data class DemoAsset(
    val title: String,
    val orgCode: String,
    val assetId: String,
    val accessToken: String,
    val cloudfrontUrl: String? = null,
    val drm: Boolean = false
)

@Composable
private fun CustomFields(
    orgCode: String,
    onOrgCodeChange: (String) -> Unit,
    assetId: String,
    onAssetIdChange: (String) -> Unit,
    accessToken: String,
    onAccessTokenChange: (String) -> Unit,
    onPlay: () -> Unit
) {
    Column(
        modifier = Modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        val textFieldColors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedBorderColor = Color(0xFF6200EE),
            unfocusedBorderColor = Color.Gray,
            focusedLabelColor = Color(0xFF6200EE),
            unfocusedLabelColor = Color.Gray,
            cursorColor = Color(0xFF6200EE)
        )

        OutlinedTextField(
            value = orgCode,
            onValueChange = onOrgCodeChange,
            label = { Text("Org Code") },
            colors = textFieldColors,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            singleLine = true
        )
        Spacer(modifier = Modifier.height(16.dp))
        OutlinedTextField(
            value = assetId,
            onValueChange = onAssetIdChange,
            label = { Text("Asset ID") },
            colors = textFieldColors,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            singleLine = true
        )
        Spacer(modifier = Modifier.height(16.dp))
        OutlinedTextField(
            value = accessToken,
            onValueChange = onAccessTokenChange,
            label = { Text("Access Token") },
            colors = textFieldColors,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            singleLine = true
        )

        Spacer(modifier = Modifier.height(32.dp))
        Button(
            onClick = onPlay,
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF6200EE),
                contentColor = Color.White
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(
                "Play",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun DemoList(
    modifier: Modifier = Modifier,
    assets: List<DemoAsset>,
    onPlay: (DemoAsset) -> Unit
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(assets) { asset ->
            DemoCard(
                title = asset.title,
                orgCode = asset.orgCode,
                assetId = asset.assetId,
                hasToken = asset.accessToken.isNotEmpty(),
                onClick = { onPlay(asset) }
            )
        }
    }
}

@Composable
private fun DemoCard(
    title: String,
    orgCode: String,
    assetId: String,
    hasToken: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1E1E))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(Color(0xFF6200EE), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = title.take(2).uppercase(),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp
                )
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "$orgCode / $assetId",
                    color = Color.Gray,
                    fontSize = 12.sp
                )
            }
            if (!hasToken) {
                Text(
                    text = "No token",
                    color = Color(0xFFFF5252),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "▶",
                color = Color(0xFF6200EE),
                fontSize = 20.sp
            )
        }
    }
}
