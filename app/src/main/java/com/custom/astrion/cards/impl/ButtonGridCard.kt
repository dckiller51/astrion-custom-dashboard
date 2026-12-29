package com.custom.astrion.cards.impl

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.custom.astrion.cards.CardConfig
import com.custom.astrion.cards.CardContext
import com.custom.astrion.cards.CardRenderer
import com.custom.astrion.cards.Visibility
import com.custom.astrion.cards.sendIrAction
import com.custom.astrion.ha.EntityMap
import com.custom.astrion.ha.ServiceCall
import com.custom.astrion.ui.ThemeColors
import com.custom.astrion.ui.tapCombinedClickable
import kotlinx.coroutines.flow.MutableStateFlow

/** No Activity runs anywhere: for a grid shown without an ActivityRuntime. */
private val noActiveActivities = MutableStateFlow<Map<String, String?>>(emptyMap())

/**
 * Generic grid of action buttons. Each button independently fires any
 * combination of: an HA service call ("service", optionally "entity_id" +
 * "data"), a direct Harmony device command ("harmonyDevice"+"harmonyCommand",
 * optionally "hub" — bypasses HA), a direct Harmony Activity start
 * ("activityId", optionally "hub"), and/or a local IR command
 * ("irDevice"+"irCommand", sent straight through the device's own blaster,
 * no hub/HA needed) — same Harmony/IR fields and behavior as scene_grid's,
 * just without scene_grid's composed-Activity option.
 *
 * "track": true + "room" (1.6.9), like a scene_grid tile: the button is an Activity of that room
 * (e.g. a Harmony activity), lit up with "active_color" / "active_border" (or the theme's accent
 * border) while it's the room's current one, and stopped by "stopActivity" / Power. Buttons can carry a PNG icon loaded
 * from a file path (e.g. /sdcard/astrion/icons/mos.png), a text label, or
 * both. Used for the TV-app row, Group/Ungroup, and the playlist buttons.
 *
 * A button can also change its background/border based on a Home Assistant
 * entity's live state — e.g. visually highlighting whichever source is
 * currently selected on an input_select, similar to how scene_grid
 * border-highlights the currently active Activity, but driven by an
 * arbitrary entity/state here instead:
 * - "state_entity": the entity to watch.
 * - "state_value": the state (or list of states) that counts as "active".
 * - "active_color": background color while active (hex, same format as
 *   scene_grid's "color"). Falls back to the ordinary tile background when
 *   absent/unparsable.
 * - "active_border": optional accent border while active — `true` draws
 *   the theme's accent color, or give your own hex color instead.
 *
 * Each button can also have its own colors (1.4.4), over the theme's: "color"
 * (background) and "text_color" (label), hex like scene_grid's "color".
 *
 * "page" (1.5.2) opens a dashboard page, like a scene tile's ("pageMode": "popup" floats it
 * over the current one), after the button's other actions.
 *
 * "closePopup": true dismisses whichever popup is currently open, fired
 * after every other action on that button — e.g. a small TV/Projector
 * popup (opened via a scene_grid/title tile's own "pageMode": "popup")
 * where each source button here sends its IR/Harmony command and closes
 * the popup in the same tap.
 *
 * "long_press_only": true (1.4.1) makes a tap do nothing: the button's action is sent only when
 * it's held (and its "long_press" block, if any, is not used).
 *
 * "long_press": { ... } adds a separate action fired when the button is
 * held (touch long-press or held D-pad CENTER) instead of tapped — same
 * action fields as a button, see GridLongPress.kt. Without it, a hold is
 * just a tap.
 *
 * "visibility": [ ... ] shows the button only while those Home Assistant rules hold (see
 * Visibility), e.g. `[{ "condition": "state", "entity": "lock.front_door", "state_not": "locked" }]`;
 * the buttons after it move up to close the gap.
 *
 * Config shape:
 *   { "type": "button_grid", "options": {
 *       "columns": 3,
 *       "iconPosition": "left",
 *       "show_labels": false,              // 1.4.0: buttons with an icon show only the icon
 *       "buttons": [
 *         { "name": "Group",   "service": "script.group",
 *           "long_press": { "service": "script.ungroup" } },
 *         { "name": "Disco",   "icon": "/sdcard/astrion/icons/disco.png",
 *           "service": "script.playlist_disco" },
 *         { "name": "Netflix", "service": "media_player.play_media",
 *           "entity_id": "media_player.the_club_tvv",
 *           "data": { "media_content_type": "app", "media_content_id": "com.netflix.ninja" } },
 *         { "name": "HDMI 1", "irDevice": "samsung_hw_m550", "irCommand": "hdmi1", "closePopup": true },
 *         { "name": "Volume Up", "harmonyDevice": "62845789", "harmonyCommand": "VolumeUp", "hub": "salon_hub" },
 *         { "name": "Watch TV", "activityId": "39568252", "hub": "salon_hub" },
 *         { "name": "TV", "service": "script.select_source_tv",
 *           "state_entity": "input_select.living_room_source", "state_value": "TV",
 *           "active_color": "#FF2A4954", "active_border": true }
 *       ]
 *   } }
 */
class ButtonGridCard : CardRenderer {
    override val type = "button_grid"

    @Suppress("UNCHECKED_CAST")
    @Composable
    override fun Render(config: CardConfig, ctx: CardContext) {
        val columns = config.int("columns", 3).coerceAtLeast(1)
        // A button whose `visibility` rules don't hold is left out, so the others close the gap.
        val buttons =
            (config.options["buttons"] as? List<Map<String, Any?>>)
                .orEmpty()
                .filter { Visibility.isVisible(it["visibility"], ctx.entities) }
        // Card-wide — every button in the grid shares one layout, same idea as
        // "columns". Unrecognized/missing values fall back to "top", the
        // original (and only, before this) behavior.
        // 1.3.7: tile_height (dp) and font_size (sp) for bigger buttons, e.g. a keypad.
        val style =
            GridStyle(
                iconPosition = IconPosition.from(config.string("iconPosition")),
                tileHeight = config.int("tile_height").takeIf { it > 0 },
                fontSize = config.int("font_size").takeIf { it > 0 },
                showLabels = config.bool("show_labels", true),
                iconStyle = GridIconStyle.of(config, DEFAULT_ICON_DP)
            )

        // 1.6.9: which Activity runs in each room, to light up a tracked button (as scene_grid does).
        val activeByRoom by (ctx.activityRuntime?.activeByRoom ?: noActiveActivities).collectAsState()

        GridRows(buttons, columns, config.bool("center_last_row")) { b ->
            // Optional separate "long_press" block — see GridLongPress.kt.
            // Null when absent, so a hold stays a plain tap (unchanged).
            val onLongPress = longPressActionOf(b)?.let { lp -> { fireGridLongPress(ctx, lp, b["hub"] as? String) } }
            // "long_press_only" (1.4.1): a tap does nothing, holding sends the button's action — for
            // a key that must not go off by mistake (Record next to a number pad).
            val actions =
                if (b["long_press_only"] == true) {
                    GridButtonActions(onClick = {}, onLongClick = { fire(ctx, b) })
                } else {
                    GridButtonActions(onClick = { fire(ctx, b) }, onLongClick = onLongPress)
                }
            GridButton(b, Modifier.weight(1f), ctx.theme, style, lookOf(b, ctx, activeByRoom), actions)
        }
    }

    /** Fires every action this button carries, independently — "service"
     * (a plain HA service call), a direct Harmony device command
     * ("harmonyDevice"+"harmonyCommand", optionally "hub"), a direct
     * Harmony Activity start ("activityId", optionally "hub" — bypasses
     * HA, same as scene_grid's own Harmony-activity mode), and a local IR
     * command ("irDevice"+"irCommand", no hub needed). A button can carry
     * any combination — most will only set one, but e.g. a button could
     * both call an HA service AND send a direct IR command in one tap.
     * "closePopup": true dismisses whichever popup is currently open,
     * fired last so it runs after every action above — the exact
     * TV/Projector-source-picker-inside-a-popup case scene_grid's own
     * "closePopup" documents, just as likely (if not more) on a
     * button_grid button. No-op when no popup is open. See the class doc
     * for the full config shape. */
    private fun fire(ctx: CardContext, b: Map<String, Any?>) = fireButtonAction(ctx, b)

    /** True when this button's optional `"state_entity"`/`"state_value"`
     * condition currently matches — see the class doc for the conditional-
     * styling shape. False (never "active") whenever either field is
     * missing, so an ordinary button without them renders exactly as
     * before. `state_value` accepts either a single state string or a list
     * of them, so one button can highlight for more than one matching
     * state. */
    private fun isConditionActive(b: Map<String, Any?>, entities: EntityMap): Boolean {
        val stateEntity = b["state_entity"] as? String ?: return false
        val current = entities[stateEntity]?.state ?: return false
        return when (val target = b["state_value"]) {
            is String -> current == target
            is List<*> -> target.any { it == current }
            else -> false
        }
    }

    /** The button's background — `"active_color"` while active when set and parsable, otherwise
     * its own `"color"` (1.4.4), otherwise the theme's control background. */
    private fun tileBackground(b: Map<String, Any?>, active: Boolean, theme: ThemeColors): Color =
        (if (active) parseHexColor(b["active_color"] as? String) else null)
            ?: parseHexColor(b["color"] as? String)
            ?: theme.controlBackground

    /** The optional border while active — `"active_border"` in the config: `true` draws
     * `theme.accent`, a hex string draws that color instead, anything else none. */
    private fun activeBorderColor(b: Map<String, Any?>, theme: ThemeColors): Color? = when (val raw = b["active_border"]) {
        is Boolean -> if (raw) theme.accent else null
        is String -> parseHexColor(raw)
        else -> null
    }

    /** How a button looks right now: [active] (its "active_color"), and its border, if any. */
    private class TileLook(val active: Boolean, val border: Color?)

    /**
     * Both highlights, as scene_grid combines them: its "state_entity" condition, and (1.6.9) the
     * Activity it tracks being its room's current one. A tracked button without "state_entity"
     * takes its "active_color" / "active_border" while its Activity runs, otherwise the accent border.
     */
    private fun lookOf(b: Map<String, Any?>, ctx: CardContext, activeByRoom: Map<String, String?>): TileLook {
        val stateActive = isConditionActive(b, ctx.entities)
        val activityActive = ctx.activityRuntime?.isActiveTile(b, activeByRoom) == true
        val activeLook = stateActive || (activityActive && b["state_entity"] == null)
        val border = (if (activeLook) activeBorderColor(b, ctx.theme) else null) ?: ctx.theme.accent.takeIf { activityActive }
        return TileLook(activeLook, border)
    }

    /** Tap + optional long-press callbacks for [GridButton], bundled so
     * adding long-press didn't push it over detekt's parameter-count
     * threshold. [onLongClick] is null when the button has no "long_press". */
    private class GridButtonActions(val onClick: () -> Unit, val onLongClick: (() -> Unit)?)

    /** Card-wide look of every button: icon position, and the optional height / text size. */
    /** [showLabels] false (1.4.0): a button with an icon shows the icon only; its name stays for accessibility. */
    private class GridStyle(
        val iconPosition: IconPosition,
        val tileHeight: Int?,
        val fontSize: Int?,
        val showLabels: Boolean = true,
        /** `icon_size`, `icon_fit`, `icon_trim` (1.5.0). */
        val iconStyle: GridIconStyle = GridIconStyle(DEFAULT_ICON_DP, GridIconStyle.FIT_CONTAIN, false)
    ) {
        /** A button's name shows when it has one, unless the label is hidden and the button has an icon. */
        fun showsLabel(name: String?, hasIcon: Boolean): Boolean = !name.isNullOrBlank() && (showLabels || !hasIcon)
    }

    @Composable
    private fun GridButton(
        b: Map<String, Any?>,
        modifier: Modifier,
        theme: ThemeColors,
        style: GridStyle,
        look: TileLook,
        actions: GridButtonActions
    ) {
        val name = b["name"] as? String
        val iconPath = b["icon"] as? String
        val bitmap = rememberGridIcon(iconPath, style.iconStyle)
        val hasIcon = bitmap != null
        val hasName = style.showsLabel(name, hasIcon)
        val active = look.active
        // left/right lay the icon and label side by side, so the tile doesn't
        // need the extra vertical room top/bottom do to fit both.
        val iconPosition = style.iconPosition
        val sideBySide = iconPosition.sideBySide

        val icon: @Composable () -> Unit = {
            if (bitmap != null) GridIconImage(bitmap, name, style.iconStyle)
        }
        val label: @Composable () -> Unit = {
            if (hasName) {
                Text(
                    name!!,
                    color = parseHexColor(b["text_color"] as? String) ?: theme.primaryText,
                    fontSize = (style.fontSize ?: if (hasIcon) 12 else 15).sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }

        val boxModifier =
            modifier
                .height((style.tileHeight ?: defaultHeight(hasIcon, sideBySide, style.iconStyle.size)).dp)
                .clip(RoundedCornerShape(14.dp))
                .background(tileBackground(b, active, theme))
                .then(look.border?.let { Modifier.border(2.dp, it, RoundedCornerShape(14.dp)) } ?: Modifier)
                .tapCombinedClickable(RoundedCornerShape(14.dp), onLongClick = actions.onLongClick, onClick = actions.onClick)
                .padding(6.dp)

        if (sideBySide) {
            GridButtonRow(boxModifier, iconPosition == IconPosition.LEFT, hasIcon && hasName, icon, label)
        } else {
            GridButtonColumn(boxModifier, iconPosition == IconPosition.BOTTOM, hasIcon && hasName, icon, label)
        }
    }

    /** left/right layout — icon and label side by side. Split out of
     * [GridButton] purely to keep that function's cyclomatic complexity
     * under detekt's threshold; no behavior difference from having it
     * inline. */
    @Composable
    private fun GridButtonRow(
        modifier: Modifier,
        iconFirst: Boolean,
        showSpacer: Boolean,
        icon: @Composable () -> Unit,
        label: @Composable () -> Unit
    ) {
        Row(modifier = modifier, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            if (iconFirst) {
                icon()
                if (showSpacer) Spacer(Modifier.width(6.dp))
                label()
            } else {
                label()
                if (showSpacer) Spacer(Modifier.width(6.dp))
                icon()
            }
        }
    }

    /** top/bottom layout — icon above or below the label. See
     * [GridButtonRow]'s doc comment. */
    @Composable
    private fun GridButtonColumn(
        modifier: Modifier,
        iconLast: Boolean,
        showSpacer: Boolean,
        icon: @Composable () -> Unit,
        label: @Composable () -> Unit
    ) {
        Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            if (iconLast) {
                label()
                if (showSpacer) Spacer(Modifier.height(4.dp))
                icon()
            } else {
                icon()
                if (showSpacer) Spacer(Modifier.height(4.dp))
                label()
            }
        }
    }
}

/** The icon's height when the card sets no `icon_size`. */
private const val DEFAULT_ICON_DP = 32

/** A tile's height without `tile_height`: 68 dp with an icon over its label, 48 beside it or
 * without one; taller for a bigger icon (1.5.0). */
private fun defaultHeight(hasIcon: Boolean, sideBySide: Boolean, iconDp: Int): Int = when {
    !hasIcon -> 48
    sideBySide -> maxOf(48, iconDp + 16)
    else -> maxOf(68, iconDp + 36)
}

/**
 * A button's action (a service, a Harmony command or activity, IR, a page): the button grid's, and
 * the TV guide card's channels (1.6.0), which take the same keys.
 */
@Suppress("UNCHECKED_CAST")
internal fun fireButtonAction(ctx: CardContext, b: Map<String, Any?>) {
    val service = b["service"] as? String
    if (service != null) {
        val domain = service.substringBefore('.')
        val svc = service.substringAfter('.')
        val entityId = b["entity_id"] as? String
        val data = (b["data"] as? Map<String, Any?>).orEmpty()
        ctx.client.callService(
            ServiceCall.of(domain, svc, entityId, *data.entries.map { it.key to it.value }.toTypedArray())
        )
    }
    val hub = b["hub"] as? String
    val harmonyDevice = b["harmonyDevice"] as? String
    val harmonyCommand = b["harmonyCommand"] as? String
    if (harmonyDevice != null && harmonyCommand != null) {
        ctx.sendHarmonyCommand(harmonyDevice, harmonyCommand, hub)
    }
    (b["activityId"] as? String)?.let { ctx.startHarmonyActivity(it, hub) }
    (b["stopActivity"] as? String)?.let(ctx.stopActivity)
    ctx.sendIrAction(b)
    // 1.6.9: a "track": true button becomes its room's current Activity (no-op otherwise).
    ctx.activityRuntime?.trackTap(b)
    if (b["closePopup"] == true) ctx.closePopup()
    // "page" (1.5.2), like a scene tile's: after the rest, so a popup it opens isn't the one closed.
    (b["page"] as? String)?.takeIf { it.isNotBlank() }?.let { page ->
        if (b["pageMode"] == "popup") ctx.openPagePopup(page) else ctx.navigateToPage(page)
    }
}
