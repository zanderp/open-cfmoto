// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.graphics.Color
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.BackgroundLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.backgroundColor
import org.maplibre.android.style.layers.PropertyFactory.fillColor
import org.maplibre.android.style.layers.PropertyFactory.fillExtrusionColor
import org.maplibre.android.style.layers.PropertyFactory.fillExtrusionOpacity
import org.maplibre.android.style.layers.PropertyFactory.fillOutlineColor
import org.maplibre.android.style.layers.PropertyFactory.lineColor
import org.maplibre.android.style.layers.PropertyFactory.textColor
import org.maplibre.android.style.layers.PropertyFactory.textHaloBlur
import org.maplibre.android.style.layers.PropertyFactory.textHaloColor
import org.maplibre.android.style.layers.PropertyFactory.textHaloWidth
import org.maplibre.android.style.layers.PropertyFactory.textSize
import org.maplibre.android.style.layers.SymbolLayer

/**
 * OpenCfMoto's own map look, painted over any OpenMapTiles-schema style (OpenFreeMap Liberty /
 * Dark or a downloaded region pack). Day: calm grey land, white roads with soft casings, warm
 * yellow motorways, light blue water, soft green parks. Night: deep blue-grey land, lit grey
 * roads, amber motorways, dark see-through buildings. Fewer shop/POI icons while riding.
 * Close to what riders know from Google Maps / Waze, but entirely open data and no API key.
 *
 * Layers are matched by their OpenMapTiles source-layer and id keywords rather than exact ids,
 * so it keeps working across base styles and if one renames a layer.
 */
object MapLook {
    private class Palette(
        val land: String,
        val residential: String,
        val park: String,
        val wood: String,
        val water: String,
        val building: String,
        val building3d: String,
        val building3dOpacity: Float,
        val road: String,
        val roadCasing: String,
        val motorway: String,
        val motorwayCasing: String,
        val trunk: String,
        val trunkCasing: String,
    )

    private val DAY = Palette(
        land = "#F2F2EE", residential = "#EBEBE6", park = "#CDEBC5", wood = "#C3E2B9",
        water = "#A8D4F5", building = "#E2E0DB", building3d = "#E4E2DD", building3dOpacity = 0.55f,
        road = "#FFFFFF", roadCasing = "#D2D5DA",
        motorway = "#FDD663", motorwayCasing = "#E3AC2F", trunk = "#FFE8A3", trunkCasing = "#E6C46C",
    )

    private val NIGHT = Palette(
        land = "#1B222C", residential = "#1F2731", park = "#1C3024", wood = "#1A2E22",
        water = "#0F2A44", building = "#262E39", building3d = "#2E3743", building3dOpacity = 0.6f,
        road = "#3D4757", roadCasing = "#28303B",
        motorway = "#9A7A34", motorwayCasing = "#5F4C22", trunk = "#6E6040", trunkCasing = "#4A4130",
    )

    /** Shops, cafés, … appear only when zoomed right in, like the navigation view of Waze. */
    private const val POI_MIN_ZOOM = 16.5f

    fun apply(style: Style, night: Boolean) {
        val p = if (night) NIGHT else DAY
        for (layer in style.layers) {
            try {
                when (layer) {
                    is BackgroundLayer -> layer.setProperties(backgroundColor(Color.parseColor(p.land)))
                    is FillLayer -> fill(layer, p)
                    // See-through blocks: context without hiding the road ahead.
                    is FillExtrusionLayer ->
                        if (layer.sourceLayer == "building") {
                            layer.setProperties(
                                fillExtrusionColor(Color.parseColor(p.building3d)),
                                fillExtrusionOpacity(p.building3dOpacity),
                            )
                        }
                    is LineLayer -> line(layer, p)
                    is SymbolLayer -> {
                        if (layer.sourceLayer == "poi" && layer.minZoom < POI_MIN_ZOOM) layer.minZoom = POI_MIN_ZOOM
                        if (night) nightLabel(layer)
                    }
                }
            } catch (e: Exception) {
                LogBus.log("[MAP] look: skipped ${layer.id}: $e")
            }
        }
    }

    /**
     * The dark base style writes names in dark grey on near black: light text with a dark edge
     * instead, towns brighter and bigger than street names so they are read first.
     */
    private fun nightLabel(layer: SymbolLayer) {
        val id = layer.id.lowercase()
        val (color, size) = when (layer.sourceLayer) {
            "place" -> when {
                "city" in id -> "#FFFFFF" to 17f
                "town" in id -> "#F2F5FA" to 15f
                "village" in id -> "#DDE3EB" to 13f
                "country" in id || "state" in id -> "#DDE3EB" to null
                else -> "#C3CCD8" to 12f
            }
            "transportation_name" -> "#B7C1CE" to 11f
            "water_name", "waterway" -> "#7FB2E0" to null
            else -> return
        }
        layer.setProperties(
            textColor(Color.parseColor(color)),
            textHaloColor(Color.parseColor("#E610151C")),
            textHaloWidth(1.6f),
            textHaloBlur(0.4f),
        )
        size?.let { layer.setProperties(textSize(it)) }
    }

    private fun fill(layer: FillLayer, p: Palette) {
        val id = layer.id.lowercase()
        val color = when (layer.sourceLayer) {
            "water" -> p.water
            "park" -> p.park
            "building" -> p.building
            "landcover" -> when {
                "wood" in id || "forest" in id -> p.wood
                "grass" in id || "meadow" in id || "park" in id -> p.park
                else -> return
            }
            "landuse" -> when {
                "residential" in id -> p.residential
                "park" in id || "cemetery" in id -> p.park
                else -> return
            }
            else -> return
        }
        val c = Color.parseColor(color)
        layer.setProperties(fillColor(c), fillOutlineColor(c))
    }

    private fun line(layer: LineLayer, p: Palette) {
        val id = layer.id.lowercase()
        when (layer.sourceLayer) {
            "waterway" -> layer.setProperties(lineColor(Color.parseColor(p.water)))
            "transportation" -> {
                if (SKIP_ROADS.any { it in id }) return
                val casing = "casing" in id || "outline" in id
                val color = when {
                    "motorway" in id -> if (casing) p.motorwayCasing else p.motorway
                    "trunk" in id -> if (casing) p.trunkCasing else p.trunk
                    else -> if (casing) p.roadCasing else p.road
                }
                layer.setProperties(lineColor(Color.parseColor(color)))
            }
        }
    }

    /** Line layers of the transportation source-layer that aren't roads for cars/bikes. */
    private val SKIP_ROADS = listOf(
        "rail", "transit", "path", "pedestrian", "cycle", "track", "pier", "ferry", "aerialway",
        "cable", "aeroway",
    )
}
