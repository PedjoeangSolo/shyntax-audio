package com.shyntax.audio

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Track metadata details & manual editor dialog in SHYNTAX dark + ice blue style.
 *
 * - Clearly shows the source of each field (Edit manual / Tag berkas / MusicBrainz / Tebakan lokal)
 *   so local guesses never masquerade as embedded file tags.
 * - Saves manual edits to the app library cache (keyed by URI); never writes to original audio files.
 * - Offers a manual force re-lookup via MusicBrainz (sending only clean title + duration).
 */
@Composable
fun TrackMetadataDialog(
    track: Track,
    onlineMetadataEnabled: Boolean,
    onlineLookupBusy: Boolean,
    onlineLookupStatusMessage: String,
    onSaveManual: (title: String, artist: String, album: String) -> Unit,
    onForceOnlineLookup: () -> Unit,
    onDismiss: () -> Unit
) {
    var titleInput by remember(track.uri, track.title) { mutableStateOf(track.title) }
    var artistInput by remember(track.uri, track.artist) {
        mutableStateOf(
            if (MetadataPrecedence.isPlaceholderArtist(track.artist)) "" else track.artist
        )
    }
    var albumInput by remember(track.uri, track.album) {
        mutableStateOf(
            if (MetadataPrecedence.isPlaceholderAlbum(track.album)) "" else track.album
        )
    }

    val hasLocalGuess = track.titleSource == MetadataSource.LOCAL_GUESS ||
        track.artistSource == MetadataSource.LOCAL_GUESS ||
        track.albumSource == MetadataSource.LOCAL_GUESS

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = ShyntaxIce,
        unfocusedBorderColor = ShyntaxBorder,
        focusedTextColor = Color.White,
        unfocusedTextColor = Color.White,
        focusedLabelColor = ShyntaxIce,
        unfocusedLabelColor = ShyntaxMuted,
        cursorColor = ShyntaxIce
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ShyntaxPanel,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "METADATA LAGU",
                    color = ShyntaxIce,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp
                )
                Text(
                    text = "Detail & Edit",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    color = ShyntaxPanelRaised,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        ShyntaxSectionHeader("Sumber Metadata")
                        ShyntaxInfoRow(
                            label = "Judul",
                            value = track.titleSource.label,
                            valueColor = sourceTint(track.titleSource)
                        )
                        ShyntaxInfoRow(
                            label = "Artis",
                            value = track.artistSource.label,
                            valueColor = sourceTint(track.artistSource)
                        )
                        ShyntaxInfoRow(
                            label = "Album",
                            value = track.albumSource.label,
                            valueColor = sourceTint(track.albumSource)
                        )
                        ShyntaxInfoRow(
                            label = "Sampul",
                            value = track.artworkSource.label,
                            valueColor = sourceTint(track.artworkSource)
                        )
                        ShyntaxInfoRow(
                            label = "Lookup online",
                            value = if (!onlineMetadataEnabled) {
                                "Nonaktif di pengaturan"
                            } else {
                                track.onlineLookupStatus.label
                            },
                            valueColor = if (track.onlineLookupStatus == OnlineLookupStatus.FOUND) {
                                ShyntaxIce
                            } else {
                                ShyntaxMuted
                            }
                        )
                    }
                }

                if (hasLocalGuess) {
                    ShyntaxNoticeBanner(
                        title = "Tebakan lokal aktif",
                        message = "Sebagian info ditebak dari nama berkas/folder, bukan tag asli di dalam berkas.",
                        isWarning = true
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ShyntaxSectionHeader("Edit Manual")
                    OutlinedTextField(
                        value = titleInput,
                        onValueChange = { titleInput = it },
                        label = { Text("Judul") },
                        singleLine = true,
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = artistInput,
                        onValueChange = { artistInput = it },
                        label = { Text("Artis") },
                        placeholder = { Text(MetadataPrecedence.UNKNOWN_ARTIST, color = ShyntaxMuted) },
                        singleLine = true,
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = albumInput,
                        onValueChange = { albumInput = it },
                        label = { Text("Album") },
                        placeholder = { Text(MetadataPrecedence.UNKNOWN_ALBUM, color = ShyntaxMuted) },
                        singleLine = true,
                        colors = fieldColors,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "Edit manual menang atas semua sumber, disimpan di cache aplikasi (berkas lagu asli tidak pernah diubah), dan bertahan saat pindai ulang.",
                        color = ShyntaxMuted,
                        fontSize = 11.sp
                    )
                }

                Surface(
                    color = ShyntaxPanelRaised,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, ShyntaxBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ShyntaxSectionHeader("Pencarian Online")
                        Text(
                            text = "Kirim judul bersih & durasi saja ke MusicBrainz. Tidak menimpa edit manual atau tag asli berkas.",
                            color = ShyntaxMuted,
                            fontSize = 11.sp
                        )
                        val canSearchOnline = onlineMetadataEnabled && track.durationMs > 0L && !onlineLookupBusy
                        OutlinedButton(
                            onClick = onForceOnlineLookup,
                            enabled = canSearchOnline,
                            border = BorderStroke(1.dp, if (canSearchOnline) ShyntaxIce else ShyntaxBorder),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = ShyntaxIce,
                                disabledContentColor = ShyntaxMuted
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when {
                                    onlineLookupBusy -> "Mencari di MusicBrainz…"
                                    !onlineMetadataEnabled -> "Nonaktif (aktifkan di Pengaturan)"
                                    track.durationMs <= 0L -> "Durasi belum terbaca"
                                    else -> "Cari ulang di MusicBrainz"
                                },
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        if (onlineLookupStatusMessage.isNotBlank()) {
                            Text(
                                text = onlineLookupStatusMessage,
                                color = ShyntaxIce,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Batal", color = ShyntaxMuted)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSaveManual(titleInput, artistInput, albumInput) }) {
                Text("Simpan", color = ShyntaxIce, fontWeight = FontWeight.Bold)
            }
        }
    )
}

private fun sourceTint(source: MetadataSource): Color = when (source) {
    MetadataSource.MANUAL -> ShyntaxIce
    MetadataSource.EMBEDDED_TAG -> Color.White
    MetadataSource.ONLINE_MUSICBRAINZ -> Color(0xFF9BE7FF)
    MetadataSource.LOCAL_GUESS -> ShyntaxWarning
    MetadataSource.NONE -> ShyntaxMuted
}
