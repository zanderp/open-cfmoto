package dev.zanderp.opencfmoto

import java.util.Locale

/**
 * Turn-by-turn wording for the dash and the voice. [GpxVoice] speaks with the phone's language,
 * so the phrases follow it too: French on a French phone, English otherwise (the other app
 * languages have no navigation wording yet). Pure Kotlin like [GpxNav], no Context needed.
 */
object NavPhrases {
    private val fr: Boolean get() = Locale.getDefault().language == "fr"

    /** "In 300 m, turn left". */
    fun inDistance(distance: String, instruction: String): String =
        if (fr) "Dans $distance, $instruction" else "In $distance, $instruction"

    fun approaching(name: String): String = if (fr) "Vous approchez de $name" else "Approaching $name"

    val waypoint: String get() = if (fr) "repère" else "waypoint"

    /** Spoken maneuver from an OSRM step, without distance: "turn right onto Main St". */
    fun instruction(type: String, modifier: String?, road: String?, exit: Int?): String {
        val m = modifier?.lowercase()
        return if (fr) instructionFr(type.lowercase(), m, road, exit) else instructionEn(type.lowercase(), m, road, exit)
    }

    private fun instructionEn(type: String, m: String?, road: String?, exit: Int?): String {
        val onto = if (road != null) " onto $road" else ""
        return when (type) {
            "roundabout", "rotary", "roundabout turn" ->
                if (exit != null) "at the roundabout take exit $exit$onto"
                else "at the roundabout${modWordEn(m)?.let { ", $it" } ?: ""}$onto"
            "merge" -> "merge${modWordEn(m)?.let { " $it" } ?: ""}$onto"
            "fork" -> "keep ${sideWordEn(m) ?: "ahead"}$onto"
            "on ramp" -> "take the ramp${modWordEn(m)?.let { " $it" } ?: ""}$onto"
            "off ramp" -> "take the exit${modWordEn(m)?.let { " $it" } ?: ""}$onto"
            "end of road" -> "turn ${sideWordEn(m) ?: "ahead"}$onto"
            "new name", "continue" -> if (road != null) "continue onto $road" else "continue straight"
            "arrive" -> "you have arrived"
            else -> when (m) {
                "uturn" -> "make a U-turn$onto"
                null, "straight" -> "continue straight$onto"
                else -> "turn ${modWordEn(m)}$onto"
            }
        }
    }

    private fun instructionFr(type: String, m: String?, road: String?, exit: Int?): String {
        val onto = if (road != null) " sur $road" else ""
        return when (type) {
            "roundabout", "rotary", "roundabout turn" ->
                if (exit != null) "au rond-point, prenez la ${ordinalFr(exit)} sortie$onto"
                else "au rond-point${modWordFr(m)?.let { ", $it" } ?: ""}$onto"
            "merge" -> "insérez-vous${modWordFr(m)?.let { " $it" } ?: ""}$onto"
            "fork" -> "restez ${sideWordFr(m) ?: "en face"}$onto"
            "on ramp" -> "prenez la bretelle${modWordFr(m)?.let { " $it" } ?: ""}$onto"
            "off ramp" -> "prenez la sortie${modWordFr(m)?.let { " $it" } ?: ""}$onto"
            "end of road" -> "tournez ${sideWordFr(m) ?: "tout droit"}$onto"
            "new name", "continue" -> if (road != null) "continuez sur $road" else "continuez tout droit"
            "arrive" -> "vous êtes arrivé"
            else -> when (m) {
                "uturn" -> "faites demi-tour$onto"
                null, "straight" -> "continuez tout droit$onto"
                else -> "tournez ${modWordFr(m)}$onto"
            }
        }
    }

    private fun modWordEn(m: String?): String? = when (m) {
        "sharp left", "sharp right", "slight left", "slight right", "left", "right", "straight" -> m
        "uturn" -> "around"
        else -> null
    }

    private fun modWordFr(m: String?): String? = when (m) {
        "sharp left" -> "franchement à gauche"
        "sharp right" -> "franchement à droite"
        "slight left" -> "légèrement à gauche"
        "slight right" -> "légèrement à droite"
        "left" -> "à gauche"
        "right" -> "à droite"
        "straight" -> "tout droit"
        "uturn" -> "en faisant demi-tour"
        else -> null
    }

    private fun sideWordEn(m: String?): String? = when {
        m == null -> null
        m.contains("left") -> "left"
        m.contains("right") -> "right"
        else -> null
    }

    private fun sideWordFr(m: String?): String? = when {
        m == null -> null
        m.contains("left") -> "à gauche"
        m.contains("right") -> "à droite"
        else -> null
    }

    /** "1re", "2e"… — read as "première", "deuxième" by French voices. */
    private fun ordinalFr(n: Int): String = if (n == 1) "1re" else "${n}e"

    /** Spoken turn for a plain GPX track (no street names). */
    fun trackTurn(dir: GpxNav.TurnDir): String = when (dir) {
        GpxNav.TurnDir.LEFT -> if (fr) "tournez à gauche" else "turn left"
        GpxNav.TurnDir.RIGHT -> if (fr) "tournez à droite" else "turn right"
        GpxNav.TurnDir.SHARP_LEFT -> if (fr) "virage serré à gauche" else "sharp left"
        GpxNav.TurnDir.SHARP_RIGHT -> if (fr) "virage serré à droite" else "sharp right"
        else -> if (fr) "continuez" else "continue"
    }

    /** Short dash label for a plain GPX track turn. */
    fun trackTurnShort(dir: GpxNav.TurnDir): String = when (dir) {
        GpxNav.TurnDir.LEFT -> if (fr) "← Gauche" else "← Left"
        GpxNav.TurnDir.RIGHT -> if (fr) "Droite →" else "Right →"
        GpxNav.TurnDir.SHARP_LEFT -> if (fr) "←← Serré" else "←← Sharp"
        GpxNav.TurnDir.SHARP_RIGHT -> if (fr) "Serré →→" else "Sharp →→"
        else -> "↑"
    }

    /** Spoken fallback when a turn has no instruction of its own. */
    fun turnPhrase(dir: GpxNav.TurnDir): String = when (dir) {
        GpxNav.TurnDir.LEFT -> if (fr) "tournez à gauche" else "turn left"
        GpxNav.TurnDir.RIGHT -> if (fr) "tournez à droite" else "turn right"
        GpxNav.TurnDir.SHARP_LEFT -> if (fr) "tournez franchement à gauche" else "make a sharp left"
        GpxNav.TurnDir.SHARP_RIGHT -> if (fr) "tournez franchement à droite" else "make a sharp right"
        GpxNav.TurnDir.SLIGHT_LEFT -> if (fr) "serrez à gauche" else "keep left"
        GpxNav.TurnDir.SLIGHT_RIGHT -> if (fr) "serrez à droite" else "keep right"
        GpxNav.TurnDir.UTURN -> if (fr) "faites demi-tour" else "make a U-turn"
        GpxNav.TurnDir.ROUNDABOUT -> if (fr) "prenez le rond-point" else "enter the roundabout"
        GpxNav.TurnDir.MERGE_LEFT -> if (fr) "insérez-vous à gauche" else "merge left"
        GpxNav.TurnDir.MERGE_RIGHT -> if (fr) "insérez-vous à droite" else "merge right"
        GpxNav.TurnDir.FORK_LEFT -> if (fr) "restez à gauche à l'embranchement" else "keep left at the fork"
        GpxNav.TurnDir.FORK_RIGHT -> if (fr) "restez à droite à l'embranchement" else "keep right at the fork"
        GpxNav.TurnDir.ARRIVE -> if (fr) "vous êtes arrivé" else "you have arrived"
        GpxNav.TurnDir.STRAIGHT, GpxNav.TurnDir.CONTINUE -> if (fr) "continuez tout droit" else "continue straight"
    }

    /** Big maneuver label on the dash banner. */
    fun maneuverWord(dir: GpxNav.TurnDir): String = when (dir) {
        GpxNav.TurnDir.LEFT -> if (fr) "Tournez à gauche" else "Turn left"
        GpxNav.TurnDir.RIGHT -> if (fr) "Tournez à droite" else "Turn right"
        GpxNav.TurnDir.SHARP_LEFT -> if (fr) "Serré à gauche" else "Sharp left"
        GpxNav.TurnDir.SHARP_RIGHT -> if (fr) "Serré à droite" else "Sharp right"
        GpxNav.TurnDir.SLIGHT_LEFT -> if (fr) "Légèrement à gauche" else "Slight left"
        GpxNav.TurnDir.SLIGHT_RIGHT -> if (fr) "Légèrement à droite" else "Slight right"
        GpxNav.TurnDir.UTURN -> if (fr) "Demi-tour" else "U-turn"
        GpxNav.TurnDir.ROUNDABOUT -> if (fr) "Rond-point" else "Roundabout"
        GpxNav.TurnDir.MERGE_LEFT, GpxNav.TurnDir.MERGE_RIGHT -> if (fr) "Insertion" else "Merge"
        GpxNav.TurnDir.FORK_LEFT -> if (fr) "Restez à gauche" else "Keep left"
        GpxNav.TurnDir.FORK_RIGHT -> if (fr) "Restez à droite" else "Keep right"
        GpxNav.TurnDir.STRAIGHT, GpxNav.TurnDir.CONTINUE -> if (fr) "Continuez" else "Continue"
        GpxNav.TurnDir.ARRIVE -> if (fr) "Arrivée" else "Arrive"
    }

    /** Short dash label while riding back onto the route. */
    fun joinRouteWord(dir: GpxNav.TurnDir): String = when (dir) {
        GpxNav.TurnDir.LEFT -> if (fr) "Tournez à gauche" else "Turn left"
        GpxNav.TurnDir.RIGHT -> if (fr) "Tournez à droite" else "Turn right"
        GpxNav.TurnDir.SHARP_LEFT -> if (fr) "Serré à gauche" else "Sharp left"
        GpxNav.TurnDir.SHARP_RIGHT -> if (fr) "Serré à droite" else "Sharp right"
        GpxNav.TurnDir.SLIGHT_LEFT -> if (fr) "Serrez à gauche" else "Bear left"
        GpxNav.TurnDir.SLIGHT_RIGHT -> if (fr) "Serrez à droite" else "Bear right"
        GpxNav.TurnDir.UTURN -> if (fr) "Demi-tour" else "Turn around"
        GpxNav.TurnDir.STRAIGHT, GpxNav.TurnDir.CONTINUE -> if (fr) "Tout droit" else "Go ahead"
        else -> if (fr) "Vers l'itinéraire" else "To route"
    }

    /** Spoken cue while off the road / joining the route. */
    fun joinRouteSpeak(dir: GpxNav.TurnDir): String = when (dir) {
        GpxNav.TurnDir.LEFT -> if (fr) "tournez à gauche vers l'itinéraire" else "turn left toward the route"
        GpxNav.TurnDir.RIGHT -> if (fr) "tournez à droite vers l'itinéraire" else "turn right toward the route"
        GpxNav.TurnDir.SHARP_LEFT -> if (fr) "virage serré à gauche vers l'itinéraire" else "sharp left toward the route"
        GpxNav.TurnDir.SHARP_RIGHT -> if (fr) "virage serré à droite vers l'itinéraire" else "sharp right toward the route"
        GpxNav.TurnDir.SLIGHT_LEFT -> if (fr) "serrez à gauche vers l'itinéraire" else "bear left toward the route"
        GpxNav.TurnDir.SLIGHT_RIGHT -> if (fr) "serrez à droite vers l'itinéraire" else "bear right toward the route"
        GpxNav.TurnDir.UTURN -> if (fr) "faites demi-tour vers l'itinéraire" else "turn around toward the route"
        GpxNav.TurnDir.STRAIGHT, GpxNav.TurnDir.CONTINUE -> if (fr) "continuez tout droit vers l'itinéraire" else "go ahead to the route"
        else -> if (fr) "rejoignez l'itinéraire" else "head to the route"
    }

    /** Unit word for [GpxNav.roundedSpokenDistance]. */
    fun spokenUnit(unit: String): String = if (!fr) unit else when (unit) {
        "meters" -> "mètres"
        "kilometers" -> "kilomètres"
        "feet" -> "pieds"
        "miles" -> "milles"
        else -> unit
    }

    /** Route chip label from the routers ("Fast", "No toll"…); the routers keep English labels. */
    fun routeLabel(label: String): String = if (!fr) label else when (label) {
        "Fast" -> "Rapide"
        "Fun" -> "Sinueuse"
        "Alt" -> "Autre"
        "No highway" -> "Sans autoroute"
        "No toll" -> "Sans péage"
        "No hwy/toll" -> "Sans autoroute ni péage"
        else -> label
    }

    // Routing warnings shown under the route preview.
    val circuitFailed: String
        get() = if (fr) "Impossible de créer le circuit aller-retour" else "Couldn't build there-and-back circuit"
    val routeFailed: String
        get() = if (fr) "Impossible de calculer l'itinéraire" else "Couldn't work out the route"
    val circuitAvoidFailed: String
        get() = if (fr) "Impossible d'éviter autoroutes et péages : le circuit peut passer par l'autoroute"
        else "Couldn't avoid highways/tolls — circuit may use motorway"
    val offlineAvoidTolls: String
        get() = if (fr) "Autoroutes évitées hors ligne : des péages peuvent rester"
        else "Avoiding motorways offline — tolls may still appear"
    val onlineAvoidFailed: String
        get() = if (fr) "Impossible d'éviter autoroutes et péages en ligne : itinéraire normal (peut passer par l'autoroute)"
        else "Couldn't avoid highways/tolls online — showing normal (may use motorway)"

    // Compact status line under the dash widgets ([GpxNav.formatHud]).
    fun hudRoute(total: String): String = if (fr) "Trajet · $total" else "Route · $total"
    fun hudOffTrack(distance: String): String = if (fr) "ÉCART $distance" else "OFF $distance"
    fun hudAverage(speed: String): String = if (fr) "moy $speed" else "avg $speed"
    val hudWaypoint: String get() = if (fr) "repère" else "wpt"
}
