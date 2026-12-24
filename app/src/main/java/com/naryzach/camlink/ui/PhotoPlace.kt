package com.naryzach.camlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.naryzach.camlink.link.GeoText
import com.naryzach.camlink.map.PhotoPlaces

/** The color of everything that says a photo has a place. */
internal val PlaceColor = Color(0xFFFFB454)

/** In the lower left corner of a photo in the grid: what kind of file it is, and a pin when the camera knew where it was. */
@Composable
internal fun BoxScope.TileNotes(badge: String, name: String, sizeBytes: Long) {
    val known = PhotoPlaces.known.collectAsStateWithLifecycle()
    // only this tile is drawn again, and only when it is about its photo
    val hasPlace by remember(name, sizeBytes) { PhotoPlaces.keyOf(name, sizeBytes).let { key -> derivedStateOf { known.value[key] != null } } }
    Row(Modifier.align(Alignment.BottomStart).padding(4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            badge,
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp)).padding(horizontal = 4.dp, vertical = 1.dp),
        )
        if (hasPlace) {
            Icon(
                Icons.Filled.LocationOn,
                contentDescription = "Location saved",
                tint = PlaceColor,
                modifier = Modifier.size(18.dp).background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp)).padding(1.dp),
            )
        }
    }
}

/** Under a photo in the viewer: where it was taken. A tap shows that on the map. It is as high when there is nothing to say, so the photo stays where it is. */
@Composable
internal fun PlaceLine(name: String, sizeBytes: Long, onMap: () -> Unit) {
    val known by PhotoPlaces.known.collectAsStateWithLifecycle()
    val key = remember(name, sizeBytes) { PhotoPlaces.keyOf(name, sizeBytes) }
    val place = known[key]
    Row(
        Modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(8.dp)).then(if (place != null) Modifier.clickable(onClickLabel = "Show on the map", onClick = onMap) else Modifier)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (place != null) {
            Icon(Icons.Filled.LocationOn, contentDescription = null, tint = PlaceColor, modifier = Modifier.size(18.dp))
            Text(GeoText.position(place.latitude, place.longitude), style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.weight(1f))
            Text("Map", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        } else if (key in known) {
            Icon(Icons.Filled.LocationOff, contentDescription = null, tint = Color(0xFFB0B8C5), modifier = Modifier.size(18.dp))
            Text("No location in this photo", color = Color(0xFFB0B8C5), style = MaterialTheme.typography.bodySmall, maxLines = 1)
        }
    }
}
