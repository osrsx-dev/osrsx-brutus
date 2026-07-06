package io.osrsx.plugins.bossing

import io.osrsx.api.Npc
import io.osrsx.api.Skill
import io.osrsx.api.Tile
import io.osrsx.boss.ArenaMap
import io.osrsx.boss.BossSpec
import io.osrsx.boss.ChargeLineThreat
import io.osrsx.boss.DodgePlanner
import io.osrsx.boss.FightIdle
import io.osrsx.boss.FrontalArcThreat
import io.osrsx.boss.Need
import io.osrsx.boss.NpcGeom
import io.osrsx.boss.NpcMotionTracker
import io.osrsx.boss.Style
import io.osrsx.boss.Telegraph
import io.osrsx.boss.TelegraphWatcher
import io.osrsx.boss.ThreatFactory
import io.osrsx.boss.TileHover
import io.osrsx.boss.BossProvision
import io.osrsx.boss.TrackingAttacker
import io.osrsx.config.PluginConfig
import io.osrsx.plugin.HasOverlay
import io.osrsx.plugin.HasSceneOverlay
import io.osrsx.plugin.PluginDescriptor
import io.osrsx.plugin.SceneGraphics
import io.osrsx.plugin.ScriptGui
import java.awt.Color
import java.awt.Point
import java.awt.geom.AffineTransform
import kotlin.math.abs
import kotlin.math.max

/**
 * First concrete boss: **Brutus**, the F2P cow boss (Lumbridge cow field, post *The Ides of Milk*).
 *
 * Brutus is a **dodge** fight, not a prayer fight — his basic melee is only max 3, and his two real damage
 * attacks are telegraphed specials that IGNORE prayer:
 *  - **"Snort"** — a ground slam on the tiles in front of him (repeats 3× consecutively); ~4-tick warning.
 *  - **"Growl"** — a straight-line charge at your current tile; a few ticks' warning.
 * Both are avoided by a single **side-step**, cued by his overhead text. Protect-from-Melee (43 Prayer) would
 * negate the chip melee, but it's only a RECOMMENDATION here — under 43 Prayer we just tank the 3s and dodge.
 *
 * Instanced: Brutus is released from a pen, so [onBossAbsent] interacts with it. NPC ids 15626/15627 (matched
 * by name). Coordinates / pen object are config so they can be tuned against the live scene without a rebuild.
 *
 * Built on the shared `osrsx-boss-lib` engine; its live dodge/geometry viz is drawn through the SDK's
 * [HasSceneOverlay] world-paint hook.
 */
@PluginDescriptor(
    name = "Brutus",
    description = "Kills the F2P cow boss Brutus (Lumbridge cow field) by dodging his telegraphed specials.",
    author = "osrsx",
    tags = ["combat", "boss", "f2p"],
)
class BrutusPlugin : AbstractBossPlugin(), HasSceneOverlay, HasOverlay {

    object Config : PluginConfig("brutus") {
        // Confine the food picker to real combat foods instead of the whole item catalogue.
        var food by itemItem("food", "Food", "Lobster", "Food to eat during the fight (banked/bought on prep)",
            choices = listOf("Shark", "Manta ray", "Anglerfish", "Dark crab", "Karambwan", "Monkfish",
                "Swordfish", "Bass", "Lobster", "Tuna", "Salmon", "Trout", "Cake", "Bread"), browse = true)
        var eatAt by intItem("eatAt", "Eat at HP%", 55, min = 1, max = 99)
        var lockInput by boolItem("lockInput", "Lock user input", true, section = "Antiban",
            description = "Ignore physical mouse/keyboard while fighting. Released automatically on stop.")
        var overlay by boolItem("overlay", "Overlay", true, section = "Display",
            description = "Draw the collision/openness grid + safe & dodge tiles in-world.")
        var panel by boolItem("panel", "Panel", true, section = "Display",
            description = "Show the floating stats panel (HP, dodges, runtime).")
    }

    override fun config() = Config

    override fun spec() = BossSpec(
        name = "Brutus",
        npcNames = listOf("Brutus"),
        arena = ARENA,
        food = listOf(Config.food),
        eatAtHpPercent = Config.eatAt,
        defaultStyle = Style.MELEE,
        // Acquire the trip like any other plugin: bank/GE-buy a melee loadout + food, strip everything else.
        provision = BossProvision(
            gearStyles = listOf(Style.MELEE),
            food = Config.food,
            foodCount = FOOD_COUNT,
        ),
        requires = listOf(
            Need.Food("food to heal through specials (up to 19) while dodging"),
        ),
        recommends = listOf(
            Need.Level(Skill.PRAYER, 43, "Protect from Melee negates Brutus's basic melee (max 3); under 43 you just tank it and dodge"),
            Need.Equipped("Adamant scimitar", "a decent melee weapon shortens the fight, so fewer specials to dodge"),
        ),
    )

    /**
     * Call the super input but first make sure our input is locked if the config option is set.
     */
    override fun onLoop(): Long {
        if (Config.lockInput) input.lock() else input.unlock()
        return super.onLoop()
    }

    /** Brutus is a DODGE fight: side-step his telegraphed specials, otherwise just attack. We only pray if we
     *  actually have the level ([BossCore.canProtect] gates that) — otherwise we tank the max-3 melee. */
    override fun fight(boss: Npc): Long {
        steadyAttack = false // any dodge/reposition/release path leaves this false → camera stays held; only a steady
                             // idle-attack loop sets it true at the end (so the camera humanizer may glance).
        // Brutus is visible in his PEN before the fight starts, so [findBoss] returns him and we land here even
        // though the encounter hasn't begun. Starting it is: right-click gate → "Release" → confirm the
        // "Release Brutus?" dialog. Handle the dialog FIRST if it's up; it's absent entirely once the player
        // has chosen "don't ask again", in which case the gate interact starts the fight directly.
        if (dialogues.inDialogue()) {
            // Prefer the don't-ask-again Yes so future kills skip the prompt; fall back to plain Yes.
            if (!dialogues.chooseOption("don't ask again")) dialogues.chooseOption("Yes")
            resetPen() // fresh fight → rescan the pen once we're inside
            return 700
        }
        val gate = objects.closest(PEN_OBJECT, PEN_ACTION)
        if (gate != null) { gate.interact(PEN_ACTION); resetPen(); return 1200 }

        walking.enableRunIf(1) // SPRINT — specials are only dodgeable if we cover a full tile per tick
        val me = players.localPlayer()?.tile() ?: return 300
        arena.expand(me) // scan the enclosed pen ONCE per fight — HERE (not the ClientTick) so it only runs while we're
                      // actually in the arena, never while Brutus is still caged and we're outside it.
        // The per-tile DODGE targets are pre-computed in the ClientTick (off this loop, guarded on the pen existing),
        // so they stay fresh for our position and a telegraph reaction is a pure cached lookup.

        val now = System.currentTimeMillis()
        val over = boss.overheadText?.lowercase() ?: ""      // "*snorts*" / "*growls*" — substring handles the *…*
        // Effective triggers = latched (the client-tick cache) OR currently on-screen — read BEFORE the self-heal so
        // a telegraph whose overhead vanished between the tick and this loop still dodges. Then self-heal: a latch is
        // just a fast cache of the overhead, so once the text clears it must too (see [TelegraphWatcher]).
        val eff = watcher.effective(over)
        watcher.selfHeal(over)
        val snort = "slam" in eff
        val growl = "charge" in eff

        if (now - lastLog > 550) { lastLog = now; log.i("hp=${core.hpPercent()}% over='$over' open=${penOpenness(me)}") }

        // DODGE — top priority, but ONCE per telegraph: only fire when NOT already mid-dodge (the hold), else we
        // hop tile-to-tile every loop while "*snorts*" is still on screen. Reaction = cached tile + hurried click.
        if ((snort || growl) && now >= dodgeUntil) {
            watcher.consume()
            val charge = growl && !snort
            if (charge) chargesDodged++ else slamsDodged++ // panel stats
            // CHARGE → the FAST perpendicular sidestep list (preCharge). SLAM → prefer the both-safe list (we want
            // distance anyway, and landing defensible avoids an immediate reposition), else the plain slam list. Pick
            // ONE at random from the chosen list for human variety; if it's empty, fall back to the least-bad move.
            val list = if (charge) preCharge else preBoth.ifEmpty { preSlam }
            // Charge MUST clear his straight dash → a hard ≥ CHARGE_MIN_DODGE-tile move AND the safest (cleanest
            // perpendicular) tile, not the nearest-hover one; the slam arc is forgiving so there we minimise travel.
            val minDist = if (charge) CHARGE_MIN_DODGE else SLAM_MIN_DODGE
            val tile = planner.pick(list, me, minDist, nearTile = if (charge) null else hover.parked)
                ?: geomOf(boss)?.let { planner.leastBadMove(me, it, arena.snapshot) }
            dbgDodge = tile
            // Enter the committed dodge window BEFORE issuing the move. The overhead ("*snorts*") lingers for
            // several ticks, and ClientTick re-latches it (~every 20 ms) the instant [watcher.consume] above
            // clears the latch — each re-latch used to fire abortMove() and bail our OWN hurried dodge move
            // mid-flight, so it landed short and we ate the special. Gating the ClientTick abort on `now >=
            // dodgeUntil` (see [onClientTick]) means setting the window here makes the dodge move immune while
            // it runs; abortMove stays live only to interrupt an ATTACK, which never runs inside this window.
            dodgeUntil = now + if (snort) 2200 else 1300
            mouse.clearAbort() // the dodge move itself must complete — clear any interrupt flag
            tile?.let { mouse.withHurry { walking.walkStep(it, force = true, leftClickOnly = true) } }
            log.i("DODGE ${if (snort) "slam" else "charge"} -> $tile")
            return 200
        }
        if (now < dodgeUntil) {
            watcher.consume() // holding — drop stale latches
            // Don't sit dead-still through the whole dodge hold. We never re-dodge during it (the dodge above is gated
            // on now >= dodgeUntil), so it's a committed window — glide the cursor onto Brutus NOW so the attack is
            // ready the instant the hold ends, instead of the mouse only starting to move afterwards (the "pause then
            // move to attack" delay). Interruptible, and costs no dodge readiness (dodges fire via the hurried minimap).
            attacker.preHover()
            return 120
        }

        // REPOSITION before re-attacking — if our tile is short on ESCAPE ROUTES (few safe dodge tiles for the
        // scarcer special — i.e. a corner) or is badly cramped, WALK to the best open stance tile, EVEN if we just
        // repositioned. We walk STRAIGHT there (not one tile) and re-check often, so we actually leave the corner
        // (dragging aggressive Brutus into the open) instead of shuffling on its edge. [bestStanceTile] requires the
        // target to have escapes for BOTH specials.
        if (now - lastRecenter > RECENTER_MS) {
            val g = geomOf(boss) // read Brutus's geometry ONCE for the whole in-memory scan below
            if (g != null && (planner.escapeRoutes(me, g, arena.snapshot, bothThreats) < MIN_DODGE_TILES || penOpenness(me) < MIN_OPEN)) {
                val safe = planner.bestStanceTile(me, g, arena.snapshot, standUnsafe = FrontalArcThreat(g), escapes = bothThreats, seekRadius = SEEK_RADIUS)
                dbgSafe = safe
                if (safe != null && safe != me) {
                    lastRecenter = now
                    walking.walkStep(safe, force = true, leftClickOnly = true) // walk all the way to the open stance, not a single step
                    // If a special fired mid-reposition (detector aborted the step), come straight back to dodge.
                    return if (watcher.anyPending()) 15 else 300
                }
            }
        }

        // ATTACK — only when no special is up and we aren't already fighting. [attackBrutus] TRACKS the moving boss
        // and clicks only once the cursor is truly on his hull (so it attacks, never "Walk here"s into him), and
        // yields instantly to a telegraph. Then HOVER the both-safe dodge tile so a dodge is just a click.
        if (core.canProtect(Style.MELEE)) core.protect(Style.MELEE.protection)
        val specialUp = "snort" in over || "growl" in over // authoritative + self-clearing (not the sticky flags)
        // Attack even while MOVING now: the hull re-caches every frame and the triggerbot only clicks when the cursor is
        // inside that fresh hull, so camera drift from our own motion can't make it miss.
        if (!specialUp && now >= dodgeUntil && !core.isFighting(boss)) attackBrutus()
        // We're in a STEADY idle-attack now (engaged, nothing telegraphed): [manageCamera] uses this to let the
        // camera humanizer do subtle idle glances. Any dodge/reposition/hold branch above returned before here, so
        // it stays false for those loops — the camera is locked while we're actually reacting.
        steadyAttack = core.isFighting(boss) && !watcher.anyPending()
        // Self-driven camera glance while calm (the humanizer won't act in combat); afterwards it re-parks near the
        // dodge tile so we're instantly ready to dodge again.
        if (steadyAttack) idle.maybeGlance(
            suppressed = { watcher.anyPending() },
            reparkTo = { (preBoth.ifEmpty { preSlam }).minByOrNull { max(abs(it.x - me.x), abs(it.y - me.y)) } },
        )
        // Pre-hover the both-safe dodge tile — but NOT if a special already telegraphed while we attacked; then we
        // skip the hover and come straight back so the dodge fires ~100 ms sooner (a charge has little warning).
        if (!watcher.anyPending()) idle.wander(me, preBoth.ifEmpty { preSlam }) { it in arena.snapshot }
        // If a special fired while we were attacking/hovering (the detector set a flag + aborted our move), come
        // straight back so the pre-computed dodge lands, instead of waiting a full reaction delay.
        // POLL FAST between attacks: the ClientTick detects a special every ~20 ms and sets pending*, but the DODGE
        // ACTION runs here on the loop — so a long idle sleep is dead reaction time if a charge (little warning) lands
        // mid-gap. A short 60–130 ms idle keeps that worst-case window small; the loop is cheap when fighting (it just
        // reads the flags and returns), and mouse actions stay throttled regardless.
        return if (watcher.anyPending()) 15 else io.osrsx.util.Rng.uniform(60, 130)
    }

    /** After an eat/sip the cursor is out at the inventory. Instead of the base class's generic screen-centre snap,
     *  return it to the tile we were HOVERING (the parked dodge tile) so a dodge stays an instant click. [hover]
     *  still holds the pre-eat tile, so clear it first or [TileHover.park] would early-return without moving. Falls back
     *  to the nearest both-safe dodge tile (or the base centre snap) if we weren't parked anywhere. */
    override fun recenterMouse() {
        val me = players.localPlayer()?.tile()
        val tile = hover.parked
            ?: me?.let { m -> (preBoth.ifEmpty { preSlam }).minByOrNull { max(abs(it.x - m.x), abs(it.y - m.y)) } }
        if (tile != null) { hover.clear(); hover.park(tile) } else super.recenterMouse()
    }

    /** Attack the (possibly stepping) boss via the sustained-hover triggerbot ([TrackingAttacker]) — it homes onto
     *  his ClientTick-cached hull, clicks only on a sustained lock (so it attacks, never "Walk here"s into him),
     *  bails instantly on a telegraph, and follows through toward the next dodge hover after a committed click. */
    private fun attackBrutus() {
        if (watcher.anyPending()) return
        attacker.attack(interrupted = { watcher.anyPending() }, followThrough = { followThroughToHover() })
    }

    /** After committing an attack click, GLIDE the cursor off Brutus toward the near dodge tile we'll wait on — so the
     *  post-click motion is a continuous new path to the next hover spot, not a robotic dead stop on his hull. Natural
     *  speed and interruptible (a telegraphed special aborts it straight into a dodge). Records the park so the
     *  throttled [hoverDodgeTile] doesn't immediately re-move. */
    private fun followThroughToHover() {
        val me = players.localPlayer()?.tile() ?: return
        val tile = (preBoth.ifEmpty { preSlam }).minByOrNull { max(abs(it.x - me.x), abs(it.y - me.y)) } ?: return
        idle.rest() // we're heading there — rest the fidget hover
        hover.glideTo(tile) // natural speed, interruptible (aborts to a dodge if a special fires mid-glide)
    }


    /** Brutus motion tracking (hull + velocity, ClientTick-cached) and the triggerbot built on it. */
    private val tracker by lazy { NpcMotionTracker(smoothing = VEL_SMOOTH) }
    private val attacker by lazy {
        TrackingAttacker(
            mouse, tracker,
            msPerPx = ATTACK_MS_PER_PX, minMoveMs = ATTACK_MOVE_MIN_MS, maxMoveMs = ATTACK_MOVE_MAX_MS,
            dwellMs = ATTACK_DWELL_MS,
        ).also { it.onAim = { p -> dbgAim = p } } // the overlay's live aim/lock dot
    }

    private var lastLog = 0L
    // Read by [onClientTick] (client thread) to gate abortMove, written by the fight loop (plugin thread) — volatile
    // so the committed-dodge-window guard is visible across the two threads.
    @Volatile private var dodgeUntil = 0L
    private var lastRecenter = 0L
    @Volatile private var lastCompute = 0L // throttles the ClientTick pen scan + dodge-tile pre-compute
    /** Sub-tick telegraph latching, shared between the ClientTick detector and the loop (see [TelegraphWatcher]). */
    private val watcher = TelegraphWatcher(listOf(Telegraph("slam", "snort"), Telegraph("charge", "growl")))
    /** Incremental wall-aware scan of the pen (tiles + openness + clearance) — see [ArenaMap]. */
    private val arena by lazy {
        ArenaMap(walking, maxRadius = PEN_RADIUS_MAX, radiusStep = PEN_RADIUS_STEP, clearanceRange = CLEARANCE_RANGE, logTag = "brutus")
    }
    // RANKED lists of valid dodge tiles pre-computed for our position, so a telegraph reaction is an instant lookup
    // AND we can pick one at random (human variety) rather than always the single optimum.
    @Volatile private var preSlam: List<Tile> = emptyList()
    @Volatile private var preCharge: List<Tile> = emptyList()
    @Volatile private var preBoth: List<Tile> = emptyList() // safe for slam AND charge — dodge target + pre-hover
    /** Cursor-parking primitive (dodge-tile hover + post-click glide) — see [TileHover]. */
    private val hover by lazy { TileHover(camera, mouse) }
    /** Hover-wander + camera-glance antiban during a calm idle-attack — see [FightIdle]. */
    private val idle by lazy {
        FightIdle(
            hover, camera,
            stayChance = HOVER_STAY_CHANCE, wanderChance = HOVER_WANDER_CHANCE,
            glanceChance = GLANCE_CHANCE, glanceMinMs = GLANCE_MIN_MS, glanceJitterMs = GLANCE_JITTER_MS,
            glanceYawPx = GLANCE_YAW_PX, glancePitchPx = GLANCE_PITCH_PX,
        )
    }
    @Volatile private var steadyAttack = false // true only during a calm engaged loop → camera may idle-glance
    private var idleMouseWas = true             // idle-mouse humanizer's enabled state to restore on stop

    /** Don't eat while a special is telegraphed/pending — a bite would block the dodge reaction. */
    override fun canEat(): Boolean {
        if (watcher.anyPending()) return false
        val over = npcs.closest("Brutus")?.overheadText?.lowercase() ?: return true
        return !("snort" in over || "growl" in over)
    }

    /** Drop the scanned pen + reset the incremental scan so the next fight rebuilds it from scratch. Also clears the
     *  cached dodge-tile lists + debug markers so the in-world overlay goes fully blank while the boss is gone (they'd
     *  otherwise linger — the ClientTick stops recomputing them once Brutus despawns / the pen is empty). */
    private fun resetPen() {
        arena.reset(); lastCompute = 0
        preSlam = emptyList(); preCharge = emptyList(); preBoth = emptyList()
        dbgSafe = null; dbgDodge = null; dbgAim = null
        tracker.reset() // drop stale hull/velocity so the next fight re-measures from scratch
    }

    private fun penOpenness(t: Tile): Int = arena.snapshot.openness(t)

    /** Threat composition — Brutus's two specials as generic shapes: the slam is a frontal arc on his facing;
     *  the charge is a straight dash along the boss→base line. The planner does the rest. */
    private val slamThreat = ThreatFactory { _, g -> FrontalArcThreat(g) }
    private val chargeThreat = ThreatFactory { base, g -> ChargeLineThreat(base.x - g.cx, base.y - g.cy) }
    private val bothThreats = listOf(slamThreat, chargeThreat)

    /** Pure dodge/stance geometry over the scanned pen — see [DodgePlanner]. */
    private val planner = DodgePlanner(
        rangeMax = DODGE_RANGE_MAX, choices = DODGE_CHOICES,
        clearanceRange = CLEARANCE_RANGE, clearanceWeight = CLEARANCE_W,
    )

    /** Brutus's geometry ([NpcGeom]) plus the current ground-item tiles as avoid-tiles — read ONCE per scan (each
     *  field is a client-thread marshal). We prefer to dodge/stand OFF item tiles: a left-click on a tile with an
     *  item isn't "Walk here", forcing a slow right-click → walk-here (the very thing that got us hit mid-dodge). */
    private fun geomOf(boss: Npc): NpcGeom? {
        val items = runCatching { groundItems.query().mapNotNull { it.tile() }.toSet() }.getOrDefault(emptySet())
        return NpcGeom.of(boss, items)
    }

    /** Instanced boss: after a kill Brutus despawns and respawns in his pen a few ticks later. Do NOT hammer the
     *  gate while he's gone — its clickbox is 0×0 (nothing rendered), so every click just errors to chat and
     *  achieves nothing; he reappears on his own respawn timer. Just wait — once he's back in the pen [fight]
     *  finds him and does the "Release" (the gate is clickable again then). */
    override fun onBossAbsent(sp: BossSpec): Long {
        val now = System.currentTimeMillis()
        if (now - lastLog > 3000) { lastLog = now; log.i("${sp.name} not in scene — waiting for respawn") }
        resetPen() // drop the stale pen so the next fight rescans fresh
        return 900
    }

    // --- debug overlay state: the scanned PEN (openness per tile) + the safe & dodge targets, drawn in-world ---
    @Volatile private var dbgSafe: Tile? = null
    @Volatile private var dbgDodge: Tile? = null
    @Volatile private var dbgAim: Point? = null // last attack aim/lock point (screen), for the overlay

    // --- panel stats ---
    @Volatile private var slamsDodged = 0
    @Volatile private var chargesDodged = 0
    private val startedAt = System.currentTimeMillis()
    @Volatile private var startXp = -1L // total XP baseline, captured on the first panel read (ctx is live by then)

    /** Fully hold the background camera humanizer — it stands down in combat anyway, and holding stops it grabbing
     *  the mouse mid-eat/dodge. We add life ourselves via [maybeGlance] during a calm idle-attack instead. */
    override fun manageCamera(sp: io.osrsx.boss.BossSpec) = cameraControl.hold()

    override fun onBossStart() {
        // Our hover-wander owns the cursor during the fight, so silence the generic idle-mouse humanizer (it would
        // otherwise drift the cursor far from the dodge tile once we un-hold the camera for glances). Restored on stop.
        runCatching { idleMouseWas = humanizers.setIdleMouse(false) }
    }

    /** Sub-tick detection (framework-owned subscription, on the client thread where overhead text must be read):
     *  RuneLite's ClientTick fires ~every frame (~20 ms), far finer than the 600 ms GameTick, so we catch a special
     *  mid-tick and INTERRUPT whatever mouse move is in flight so the loop dodges NOW — no cross-thread marshalling. */
    override fun onClientTick() {
        val boss = npcs.closest("Brutus") ?: return
        // DETECT every frame → latch NEW telegraphs. Interrupt the in-flight move (so the loop dodges NOW) ONLY
        // when we're NOT already inside a committed dodge window (`now >= dodgeUntil`). Inside the window the loop
        // never attacks — there is nothing to interrupt — and abortMove() there would kill our OWN dodge move: the
        // overhead persists for several ticks and re-latches every frame once [watcher.consume] clears it, so an
        // ungated abort fired repeatedly, bailing the hurried dodge/attack move mid-flight (short dodge → we got
        // hit; a stale abort → the next triggerbot move no-opped). Latch every frame regardless, for the loop.
        if (watcher.onOverhead(boss.overheadText) && System.currentTimeMillis() >= dodgeUntil) {
            mouse.abortMove()
        }
        tracker.onClientTick(boss) // cache hull + finite-difference velocity, for attack tracking
        // COMPUTE the dodge tiles here (client thread → pos/pen reads are inline, no marshalling), throttled and
        // ONLY once the loop has scanned the pen (so we never compute — or light up the overlay — while Brutus is
        // still caged and we're outside the arena). Keeps the tiles fresh off the loop.
        val now = System.currentTimeMillis()
        if (arena.snapshot.tiles.isNotEmpty() && now - lastCompute >= COMPUTE_MS) {
            lastCompute = now
            val me = players.localPlayer()?.tile() ?: return
            val g = geomOf(boss) ?: return
            // Compute for where we're HEADING (RuneLite's real walk destination), not the tile we're leaving — so
            // when we arrive and a special fires, the cached dodge tiles already fit our new spot.
            val base = walking.destination() ?: me
            preSlam = planner.computeDodges(base, g, arena.snapshot, listOf(slamThreat))
            preCharge = planner.computeDodges(base, g, arena.snapshot, listOf(chargeThreat))
            preBoth = planner.computeDodges(base, g, arena.snapshot, bothThreats)
        }
    }

    override fun onBossStop() {
        runCatching { humanizers.setIdleMouse(idleMouseWas) }
    }

    /** In-world debug viz (SDK [HasSceneOverlay]): the scanned PEN (openness per tile) + the safe & dodge targets +
     *  the motion prediction. Runs on the render thread; draws nothing until a fight has scanned the pen. */
    override fun onSceneRender(scene: SceneGraphics) {
        if (!Config.overlay) return
        runCatching {
            for ((t, o) in arena.snapshot.openness) { // only PEN tiles are drawn → we SEE the enclosed area the bot is confined to
                val argb = when {
                    o >= 7 -> 0x4033FF66  // open → green
                    o >= 4 -> 0x40FFEE33  // ok → yellow
                    else -> 0x55FF8833    // cramped → orange
                }
                scene.drawTile(t, argb, 1.2f)
                scene.drawText(t, o.toString(), 0xFFECECEC.toInt())
            }
            dbgSafe?.let { scene.drawTile(it, 0xFF33CCFF.toInt(), 3f); scene.drawText(it, "R", 0xFF33CCFF.toInt()) } // reposition → cyan
            // The whole RANKED lists of valid dodge tiles (we pick one at random per telegraph): slam=orange "S",
            // charge=magenta "C", both-safe=green "B". Seeing them all makes the choice space visible.
            for (t in preSlam) { scene.drawTile(t, 0xFFFF8800.toInt(), 2f); scene.drawText(t, "S", 0xFFFF8800.toInt()) }
            for (t in preCharge) { scene.drawTile(t, 0xFFFF33CC.toInt(), 2f); scene.drawText(t, "C", 0xFFFF33CC.toInt()) }
            for (t in preBoth) { scene.drawTile(t, 0xFF33FF66.toInt(), 3f); scene.drawText(t, "B", 0xFF33FF66.toInt()) }
            dbgDodge?.let { scene.drawTile(it, 0xFFFFFF00.toInt(), 2f) }  // last dodge actually taken → yellow
            // RuneLite's real walk destination (the tile we're actually navigating to) → white "→".
            walking.destination()?.let { scene.drawTile(it, 0xFFFFFFFF.toInt(), 1.5f); scene.drawText(it, "→", 0xFFFFFFFF.toInt()) }
            drawPrediction(scene) // Brutus velocity/lead prediction (screen-space)
        }
    }

    /** Visualise the motion-prediction: his CURRENT projected centre (yellow), his PREDICTED centre after
     *  [PREDICT_VIZ_MS] of tracked velocity (cyan) with a line between, the PREDICTED hull (current hull translated
     *  by that same delta — cyan outline, i.e. where the click aims), and the last actual led aim point (red dot).
     *  All screen-space, drawn straight on the SceneGraphics' Graphics2D (this runs on the render thread). */
    private fun drawPrediction(scene: SceneGraphics) {
        val boss = npcs.closest("Brutus") ?: return
        val g = scene.graphics
        runCatching {
            val lp = boss.localPoint() ?: return
            val p0 = scene.projectLocal(lp.x, lp.y) ?: return
            g.color = Color.YELLOW
            g.drawOval(p0.x - 4, p0.y - 4, 8, 8)
            g.drawString("v=%.2f,%.2f  |v|=%.0f%%tick".format(tracker.vx, tracker.vy, Math.hypot(tracker.vx, tracker.vy) * 600 / 128 * 100), p0.x + 8, p0.y - 6)
            if (tracker.vx != 0.0 || tracker.vy != 0.0) {
                val p1 = scene.projectLocal((lp.x + tracker.vx * PREDICT_VIZ_MS).toInt(), (lp.y + tracker.vy * PREDICT_VIZ_MS).toInt())
                if (p1 != null) {
                    g.color = Color.CYAN
                    g.drawOval(p1.x - 4, p1.y - 4, 8, 8)
                    g.drawLine(p0.x, p0.y, p1.x, p1.y)
                    boss.clickbox()?.let { hull ->
                        val shifted = AffineTransform.getTranslateInstance((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble())
                        g.draw(shifted.createTransformedShape(hull))
                    }
                }
            }
            dbgAim?.let { g.color = Color.RED; g.fillOval(it.x - 3, it.y - 3, 6, 6) } // live aim / lock point
        }
    }

    // --- stats panel (SDK HasOverlay): a floating, alt-draggable readout of the fight (gated by config) ---
    override fun overlayTitle() = "Brutus"

    override fun overlayVisible() = Config.panel

    override fun onOverlay(gui: ScriptGui) {
        val inScene = npcs.closest("Brutus") != null
        gui.text("HP: ${core.hpPercent()}%")
        gui.text("Boss: ${if (inScene) "in scene" else "waiting for respawn"}")
        gui.separator()
        gui.text("Specials dodged")
        gui.text("  slam:   $slamsDodged")
        gui.text("  charge: $chargesDodged")
        gui.separator()
        gui.text("Runtime: ${runtime()}")
        gui.text("XP gained: ${"%,d".format(xpGained())}")
        if (watcher.anyPending()) gui.textColored(1f, 0.55f, 0.2f, 1f, "SPECIAL INCOMING")
    }

    private fun runtime(): String {
        val s = (System.currentTimeMillis() - startedAt) / 1000
        return "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    }

    /** Total XP gained since the panel first read it (baseline captured lazily, when [ctx] is live). */
    private fun xpGained(): Long {
        val total = io.osrsx.api.Skill.values().sumOf { s ->
            if (s == io.osrsx.api.Skill.OVERALL) 0L else runCatching { skills.experience(s).toLong() }.getOrDefault(0L)
        }
        if (startXp < 0L) { startXp = total; return 0L }
        return (total - startXp).coerceAtLeast(0L)
    }

    private companion object {
        // Brutus's arena (Lumbridge cow field) + the pen gate that releases him — fixed game facts, not config.
        val ARENA = Tile(3259, 3290, 0)
        const val PEN_OBJECT = "Gate"   // the gate object (not "Brutus") carries the "Release" action
        const val PEN_ACTION = "Release"
        const val FOOD_COUNT = 8        // food to bank/buy for a trip
        // Reposition when a stance can't dodge both specials OR is below this many steppable neighbours (badly
        // cramped, e.g. a corner). Defensible-stance quality ([hasBothDodges]) is the primary trigger; this is a floor.
        const val MIN_OPEN = 3
        const val RECENTER_MS = 250L // how often to re-evaluate/redirect the flee-to-open reposition
        const val COMPUTE_MS = 200L // ClientTick pen/dodge-tile compute cadence (150–300 ms is fine — cheap + fresh)
        const val VEL_SMOOTH = 0.4 // EMA weight for the tracked boss velocity (higher = snappier but noisier)
        const val ATTACK_MS_PER_PX = 0.5 // ms per pixel → the CONTROLLED move duration (= the exact window we lead by)
        const val ATTACK_MOVE_MIN_MS = 130L // clamp the interception move duration to a human range
        const val ATTACK_MOVE_MAX_MS = 400L
        const val ATTACK_DWELL_MS = 80L // must rest ON his hull this long before the click commits (no edge-graze misfire)
        const val PREDICT_VIZ_MS = 300.0 // lookahead used ONLY by the debug prediction overlay (not the actual click)
        // Incremental pen scan: grow the flood-fill radius by STEP each loop up to MAX. STEP gives a usable local
        // area on the first loop; MAX covers the whole arena. Kept modest so each growth's BFS stays cheap.
        const val PEN_RADIUS_STEP = 8
        const val PEN_RADIUS_MAX = 28
        // How far to look for a good stance when repositioning. Reachability keeps the search inside the pen anyway.
        const val SEEK_RADIUS = 12
        const val HOVER_WANDER_CHANCE = 0.25 // chance a fidget drifts to an adjacent valid tile vs the dodge tile
        const val HOVER_STAY_CHANCE = 0.45 // chance that, even when the rest elapses, the cursor just stays put
        const val DODGE_CHOICES = 3 // pick a dodge tile uniformly among the top-N ranked safe tiles (human variety)
        const val MIN_DODGE_TILES = 4 // want ≥ this many escape routes for the scarcer special, else flee to the open
        const val DODGE_RANGE_MAX = 5 // farthest a randomized dodge may travel (weighted toward the low end)
        const val CHARGE_MIN_DODGE = 4 // hard floor: a charge dodge moves ≥ this many tiles. 4 (not 3) gives more
                                       // perpendicular margin at the destination — a pure-perp 4-tile sidestep ≈ 4 tiles
                                       // off his line — without hurting reach-in-time (the first run tick still covers 2).
        const val SLAM_MIN_DODGE = 2 // hard floor for a slam dodge (its arc is forgiving)
        const val CLEARANCE_RANGE = 4 // a near-collision penalty fades to 0 by this many tiles from a wall/object
        const val CLEARANCE_W = 7 // per-tile weight of that penalty (slight: max ~28 at a wall, vs openness*6 etc.)
        const val GLANCE_CHANCE = 0.55 // chance a glance actually fires once its time-throttle elapses (adds irregular
                                       // spacing so it isn't metronomic). Frequency is gated by GLANCE_MIN_MS, NOT the
                                       // loop rate — the loop polls ~10×/s, so a per-loop probability would spam drags.
        const val GLANCE_MIN_MS = 3000L // minimum gap between glances (+ up to GLANCE_JITTER_MS) — time-based, loop-rate-independent
        const val GLANCE_JITTER_MS = 4000L // randomised extra gap on top of GLANCE_MIN_MS
        const val GLANCE_YAW_PX = 200.0 // max horizontal middle-drag for a glance → a clearly visible yaw turn (keeps the top-down view)
        const val GLANCE_PITCH_PX = 45.0 // SMALL vertical component — a subtle tilt only. A big pitch drag tilts the camera
                                         // off top-down, making dodge tiles project badly (behind his model / off-screen) → clipped.
    }
}
