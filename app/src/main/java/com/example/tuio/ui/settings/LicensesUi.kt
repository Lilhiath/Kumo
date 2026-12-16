package com.example.tuio.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.tuio.R
import com.example.tuio.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * An open-source component included in Kumo. [asset] = full license text in assets/licenses/
 * (null = no text to show: public domain, or a license only referenced by its [url]).
 *
 * The versions of the native components (inside libtor.so, libsqlcipher.so, libgojni.so) are the
 * ones verified in the 1.15.x APK: update them when tor-android, SQLCipher or IPtProxy change.
 */
class OssComponent(
    val id: String,
    val name: String,
    val copyright: String,
    val license: String,
    val asset: String?,
    val url: String,
)

/** Kumo's source code (GPLv3: must be stated in the app). */
const val KUMO_SOURCE_URL = "https://github.com/Lilhiath/Kumo"

/** Kumo itself: its license (GPLv3) comes from the repository's LICENSE, copied by the build. */
val KUMO_COMPONENT = OssComponent(
    "kumo", "Kumo", "Copyright (C) 2026 Kumo developers", "GNU GPL v3.0", "gpl-3.0.txt", KUMO_SOURCE_URL,
)

/** Third-party components, in display order. */
val OSS_COMPONENTS = listOf(
    OssComponent("tor", "Tor 0.4.9", "The Tor Project, Inc., Roger Dingledine, Nick Mathewson", "BSD 3-Clause", "tor.txt", "https://www.torproject.org"),
    OssComponent("tor-android", "tor-android", "The Guardian Project", "BSD 3-Clause", "tor-android.txt", "https://github.com/guardianproject/tor-android"),
    OssComponent("openssl", "OpenSSL 3.5 (in Tor)", "The OpenSSL Project Authors", "Apache 2.0", "apache-2.0.txt", "https://openssl-library.org"),
    OssComponent("libevent", "libevent 2.1 (in Tor)", "Niels Provos, Nick Mathewson", "BSD 3-Clause", "libevent.txt", "https://libevent.org"),
    OssComponent("zstd", "Zstandard 1.5 (in Tor)", "Meta Platforms, Inc. and affiliates", "BSD 3-Clause", "zstd.txt", "https://facebook.github.io/zstd/"),
    OssComponent("zlib", "zlib 1.4 (in Tor)", "Jean-loup Gailly, Mark Adler", "zlib", "zlib.txt", "https://zlib.net"),
    OssComponent("jtorctl", "jtorctl", "Nick Mathewson, Roger Dingledine", "BSD 3-Clause", "jtorctl.txt", "https://github.com/guardianproject/jtorctl"),
    OssComponent("iptproxy", "IPtProxy", "Guardian Project", "MIT", "iptproxy.txt", "https://github.com/tladesignz/IPtProxy"),
    OssComponent("lyrebird", "lyrebird (obfs4)", "The Tor Project, Yawning Angel", "BSD 2-Clause + GNU GPL v3.0", "lyrebird.txt", "https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird"),
    OssComponent("snowflake", "Snowflake", "Serene Han, Arlo Breault, The Tor Project, Inc.", "BSD 3-Clause", "snowflake.txt", "https://snowflake.torproject.org"),
    OssComponent("go", "Go (in IPtProxy)", "The Go Authors", "BSD 3-Clause", "go.txt", "https://go.dev"),
    OssComponent("sqlcipher", "SQLCipher", "Zetetic LLC", "BSD 3-Clause", "sqlcipher.txt", "https://www.zetetic.net/sqlcipher/"),
    OssComponent("libtomcrypt", "LibTomCrypt (in SQLCipher)", "LibTom Projects", "Public domain (Unlicense)", "libtomcrypt.txt", "https://www.libtom.net"),
    OssComponent("sqlite", "SQLite (in SQLCipher)", "D. Richard Hipp and contributors", "Public domain", null, "https://sqlite.org/copyright.html"),
    OssComponent("tink", "Google Tink", "Google LLC", "Apache 2.0", "apache-2.0.txt", "https://developers.google.com/tink"),
    OssComponent("zxing", "ZXing", "ZXing authors", "Apache 2.0", "apache-2.0.txt", "https://github.com/zxing/zxing"),
    OssComponent("zxing-embedded", "ZXing Android Embedded", "JourneyApps", "Apache 2.0", "apache-2.0.txt", "https://github.com/journeyapps/zxing-android-embedded"),
    OssComponent("androidx", "AndroidX, Jetpack Compose, Media3, CameraX", "The Android Open Source Project", "Apache 2.0", "apache-2.0.txt", "https://developer.android.com/jetpack"),
    OssComponent("kotlin", "Kotlin, kotlinx", "JetBrains s.r.o. and Kotlin contributors", "Apache 2.0", "apache-2.0.txt", "https://kotlinlang.org"),
    // Not code: map data, tiles and place search used by location sharing (attribution required).
    OssComponent("osm", "OpenStreetMap (map, Nominatim search)", "© OpenStreetMap contributors", "Data: ODbL 1.0 · Map tiles: CC BY-SA 2.0", null, "https://www.openstreetmap.org/copyright"),
)

fun ossComponent(id: String?): OssComponent? =
    if (id == KUMO_COMPONENT.id) KUMO_COMPONENT else OSS_COMPONENTS.firstOrNull { it.id == id }

/**
 * "Open source licenses" page: Kumo's GPL notice (copyright, no warranty, where to find the code
 * and the license) and the list of components; tapping one shows its license.
 */
@Composable
fun LicensesList(onOpen: (OssComponent) -> Unit) {
    Text(
        stringResource(R.string.licenses_kumo_notice, KUMO_SOURCE_URL),
        style = MaterialTheme.typography.bodyMedium,
        color = TextSecondary,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
    )
    LicenseRow(KUMO_COMPONENT, onOpen)
    Text(
        stringResource(R.string.licenses_third_party),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(start = 4.dp, top = 20.dp, bottom = 4.dp),
    )
    OSS_COMPONENTS.forEachIndexed { i, c ->
        if (i > 0) HorizontalDivider(color = TextSecondary.copy(alpha = 0.12f))
        LicenseRow(c, onOpen)
    }
    Text(
        stringResource(R.string.licenses_footnote),
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 16.dp),
    )
}

@Composable
private fun LicenseRow(c: OssComponent, onOpen: (OssComponent) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .then(if (c.asset != null) Modifier.clickable { onOpen(c) } else Modifier)
            .padding(horizontal = 4.dp, vertical = 10.dp),
    ) {
        Text(c.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        Text(c.copyright, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        Text(c.license + " · " + c.url.removePrefix("https://"), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
    }
}

/** Full text of a license, read from the assets (in English, as the original). */
@Composable
fun LicenseText(c: OssComponent) {
    val context = LocalContext.current
    val text by produceState<String?>(null, c.asset) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.assets.open("licenses/" + c.asset).bufferedReader().use { it.readText() } }.getOrNull()
        }
    }
    Text(c.copyright, style = MaterialTheme.typography.bodyMedium, color = TextSecondary, modifier = Modifier.padding(bottom = 4.dp))
    Text(c.url, style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.padding(bottom = 12.dp))
    Text(
        text.orEmpty(),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    )
}
