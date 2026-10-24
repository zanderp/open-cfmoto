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
import org.maplibre.android.style.layers.SymbolLayer

/**
 * OpenCfMoto's own day look, painted over any OpenMapTiles-schema style (OpenFreeMap Liberty or a
 * downloaded region pack): calm grey land, white roads with soft casings, warm yellow motorways,
 * light blue water, soft green parks, fewer shop/POI icons. Close to what riders know from
 * Google Maps / Waze, but entirely open data and no API key.
 *
 * Layers are matched by their OpenMapTiles source-layer and id keywords rather than exact ids,
 * so it keeps working if the base style renames a layer. Night keeps the base dark style.
 */
object MapLook {
    private val LAND = Color.parseColor("#F2F2EE")
    private val RESIDENTIAL = Color.parseColor("#EBEBE6")
    private val PARK = Color.parseColor("#CDEBC5")
    private val WOOD = Color.parseColor("#C3E2B9")
    private val WATER = Color.parseColor("#A8D4F5")
    private val BUILDING = Color.parseColor("#E2E0DB")
    private val BUILDING_3D = Color.parseColor("#E4E2DD")
    private val ROAD = Color.WHITE
    private val ROAD_CASING = Color.parseColor("#D2D5DA")
    private val MOTORWAY = Color.parseColor("#FDD663")
    private val MOTORWAY_CASING = Color.parseColor("#E3AC2F")
    private val TRUNK = Color.parseColor("#FFE8A3")
    private val TRUNK_CASING = Color.parseColor("#E6C46C")

    /** Shops, cafés, … appear only when zoomed right in, like the navigation view of Waze. */
    private const val POI_MIN_ZOOM = 16.5f

    fun applyDay(style: Style) {
        for (layer in style.layers) {
            try {
                when (layer) {
                    is BackgroundLayer -> layer.setProperties(backgroundColor(LAND))
                    is FillLayer -> fill(layer)
                    // Light, see-through blocks: context without hiding the road ahead.
                    is FillExtrusionLayer ->
                        if (layer.sourceLayer == "building") {
                            layer.setProperties(fillExtrusionColor(BUILDING_3D), fillExtrusionOpacity(0.55f))
                        }
                    is LineLayer -> line(layer)
                    is SymbolLayer ->
                        if (layer.sourceLayer == "poi" && layer.minZoom < POI_MIN_ZOOM) layer.minZoom = POI_MIN_ZOOM
                }
            } catch (e: Exception) {
                LogBus.log("[MAP] look: skipped ${layer.id}: $e")
            }
        }
    }

    private fun fill(layer: FillLayer) {
        val id = layer.id.lowercase()
        val color = when (layer.sourceLayer) {
            "water" -> WATER
            "park" -> PARK
            "building" -> BUILDING
            "landcover" -> when {
                "wood" in id || "forest" in id -> WOOD
                "grass" in id || "meadow" in id || "park" in id -> PARK
                else -> return
            }
            "landuse" -> when {
                "residential" in id -> RESIDENTIAL
                "park" in id || "cemetery" in id -> PARK
                else -> return
            }
            else -> return
        }
        layer.setProperties(fillColor(color), fillOutlineColor(color))
    }

    private fun line(layer: LineLayer) {
        val id = layer.id.lowercase()
        when (layer.sourceLayer) {
            "waterway" -> layer.setProperties(lineColor(WATER))
            "transportation" -> {
                if (SKIP_ROADS.any { it in id }) return
                val casing = "casing" in id || "outline" in id
                val color = when {
                    "motorway" in id -> if (casing) MOTORWAY_CASING else MOTORWAY
                    "trunk" in id -> if (casing) TRUNK_CASING else TRUNK
                    else -> if (casing) ROAD_CASING else ROAD
                }
                layer.setProperties(lineColor(color))
            }
        }
    }

    /** Line layers of the transportation source-layer that aren't roads for cars/bikes. */
    private val SKIP_ROADS = listOf(
        "rail", "transit", "path", "pedestrian", "cycle", "track", "pier", "ferry", "aerialway",
        "cable", "aeroway",
    )
}
