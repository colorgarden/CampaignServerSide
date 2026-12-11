// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 colorgarden <colorgarden@outlook.com>

package top.colorgarden.core;

import top.colorgarden.config.CampaignConfig;
import top.colorgarden.net.CampaignNetwork;
import top.colorgarden.util.CampaignException;
import top.colorgarden.util.I18n;




import arc.Events;
import arc.Core;
import arc.assets.AssetManager;
import arc.files.Fi;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Nullable;
import arc.util.Strings;
import mindustry.content.Planets;
import mindustry.core.GameState.State;
import mindustry.ctype.ContentType;
import mindustry.game.EventType.*;
import mindustry.game.Saves;
import mindustry.game.Saves.SaveSlot;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.io.MapIO;
import mindustry.io.SaveIO;
import mindustry.io.SaveMeta;
import mindustry.maps.Map;
import mindustry.maps.generators.FileMapGenerator;
import mindustry.type.Planet;
import mindustry.type.Sector;
import mindustry.type.SectorPreset;
import mindustry.world.WorldParams;

import java.util.Locale;

import static mindustry.Vars.*;

/**
 * Owns the campaign life cycle on the server: picking sectors, generating/loading them,
 * saving them back to disk and re-syncing connected clients.
 *
 * <p>Vanilla Mindustry never runs the campaign on a dedicated server: {@code Vars.control}
 * (and therefore the {@code Saves} manager used for sector slots) does not exist in headless
 * mode, and {@code Logic#sectorCapture()} explicitly skips saving. This class reimplements
 * the missing pieces with server-only APIs.</p>
 */
public class SectorService{
    /** Only used to create {@link SaveSlot} instances; sector save files are written directly. */
    public static @Nullable Saves saves;
    private static boolean initialized;

    public static void init(){
        if(initialized) return;
        initialized = true;

        saves = createSaves();

        scanSaves();
    }

    /**
     * Headless Arc never creates {@code Core.assets}, and the {@code Saves} constructor registers a
     * texture loader on it. A throwaway {@link AssetManager} is supplied for the few microseconds
     * the constructor needs, then the field is restored.
     */
    private static @Nullable Saves createSaves(){
        try{
            return new Saves();
        }catch(Throwable first){
            if(Core.assets != null){
                Log.err("[CampaignServer] " + I18n.get("campaign.log.save-manager-failed"), first);
                return null;
            }
        }

        AssetManager previous = Core.assets;
        Core.assets = new AssetManager();
        try{
            Saves created = new Saves();
            Log.info("[CampaignServer] " + I18n.get("campaign.log.save-manager-headless"));
            return created;
        }catch(Throwable second){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.save-manager-failed"), second);
            return null;
        }finally{
            Core.assets = previous;
        }
    }

    // ---------------------------------------------------------------- state helpers

    /** @return the planet used by the campaign; never null once content is loaded. */
    public static @Nullable Planet planet(){
        Object found = content.getByName(ContentType.planet, CampaignConfig.data().planet);
        if(found instanceof Planet p && p.sectors != null && p.sectors.size > 0){
            return p;
        }
        return Planets.serpulo;
    }

    /**
     * @return every planet that can host a campaign.
     *
     * <p>Vanilla ties a planet to a tech tree through {@code Planet#techTree}, which
     * {@code Planet#init} resolves with {@code TechTree.roots.find(n -> n.planet == this)}. A mod can
     * ship several tech trees whose roots never set {@code planet}, so its planets end up with a null
     * {@code techTree} while still being fully playable — the vanilla research dialog copes by listing
     * {@code TechTree.roots} directly and switching between them. Requiring a tech tree here would hide
     * those planets entirely, so a planet with sectors that vanilla marks {@code accessible} counts.</p>
     */
    public static Seq<Planet> planets(){
        Seq<Planet> result = new Seq<>();
        for(Planet planet : content.planets()){
            if(planet == null || planet.sectors == null || planet.sectors.size == 0) continue;
            //placeholder planets ship a single empty sector and are never accessible
            if(planet.techTree != null || planet.accessible) result.add(planet);
        }
        return result;
    }

    /** @return a campaign planet by internal name or localized name, ignoring case. */
    public static @Nullable Planet planetByName(@Nullable String query){
        if(query == null || query.isEmpty()) return null;

        for(Planet planet : planets()){
            if(planet.name.equalsIgnoreCase(query) || planet.localizedName.equalsIgnoreCase(query)){
                return planet;
            }
        }
        return null;
    }

    /**
     * @return the sector to enter when switching to this planet.
     *
     * <p>{@code Planet#getLastSector} remembers the last sector in the server's settings, which may
     * belong to another campaign or still be locked: entering it failed with "未解锁风化山脉". The
     * sector is therefore only used when it is unlocked; otherwise the planet's start sector wins, and
     * if even that is locked the first unlocked sector of the planet is used.</p>
     */
    public static @Nullable Sector targetFor(@Nullable Planet planet){
        if(planet == null) return null;

        Sector last = planet.getLastSector();
        if(last != null && last.unlocked()) return last;

        Sector start = planet.getStartSector();
        if(start != null && start.unlocked()) return start;

        for(Sector sector : planet.sectors){
            if(sector != null && sector.unlocked()) return sector;
        }

        return start != null ? start : last;
    }

    /**
     * Clears launch/landing pad links that point at another planet. Vanilla ignores them anyway
     * ({@code Universe#runTurn} requires {@code to.planet == planet}) and {@link #setDestination}
     * refuses to create them, but a hand-edited or older save can still contain one.
     *
     * @return how many links were cleared.
     */
    public static int sanitizeLaunchLinks(@Nullable Planet planet){
        if(planet == null) return 0;

        int cleared = 0;
        for(Sector sector : planet.sectors){
            if(sector == null || sector.info == null) continue;
            if(sector.info.destination != null && sector.info.destination.planet != planet){
                sector.info.destination = null;
                sector.saveInfo();
                cleared ++;
            }
        }
        return cleared;
    }

    /**
     * @return the registered {@link SectorPreset} for this sector, which may differ from
     *         {@code sector.preset}.
     *
     * <p>A mod can rebuild a planet's sector list and drop a copy of the preset onto the slot; the copy
     * loses the {@code techNode} that the registered content object still has. Reading
     * {@code sector.preset} alone then makes an ordinary named sector look like a bare numbered slot
     * (its {@code localizedName} equals its {@code name}), so the pickers hide it. The copy is only
     * trusted when nothing is registered under its name, which is what a genuinely numbered or
     * community-submitted slot looks like.</p>
     */
    public static @Nullable SectorPreset presetOf(@Nullable Sector sector){
        if(sector == null) return null;

        SectorPreset own = sector.preset;
        if(own != null && own.techNode != null) return own;

        //the registered object wins: it carries the tech node the pickers and the unlock rules need
        for(SectorPreset candidate : content.sectors()){
            if(candidate == null || candidate.planet != sector.planet) continue;
            if(candidate.sector == sector) return candidate;
            //a mod that rebuilt planet.sectors leaves the registered preset bound to the old Sector object,
            //so identity alone missed it and every preset lookup came back null
            if(candidate.sector != null && candidate.sector.id == sector.id) return candidate;
        }

        //fall back to a name match, which also covers a copy that kept only the name
        if(own != null){
            SectorPreset byName = content.sector(own.name);
            if(byName != null && byName.planet == sector.planet) return byName;
        }
        return own;
    }

    /** @return every sector preset that belongs to this planet. */
    public static Seq<SectorPreset> presets(@Nullable Planet planet){
        Planet target = planet == null ? planet() : planet;
        Seq<SectorPreset> result = new Seq<>();
        if(target == null) return result;

        for(SectorPreset preset : content.sectors()){
            if(preset != null && preset.planet == target && preset.sector != null){
                result.add(preset);
            }
        }
        return result;
    }

    /** @return the sector currently being played, if any. */
    public static @Nullable Sector current(){
        return state.rules == null ? null : state.rules.sector;
    }

    /** @return whether a campaign sector is currently being played. */
    public static boolean playing(){
        return state.isGame() && state.rules != null && state.rules.sector != null;
    }

    /** @return the sector to use when no explicit sector is given. */
    public static @Nullable Sector defaultSector(){
        Planet planet = planet();
        if(planet == null) return null;

        int id = CampaignConfig.data().sector;
        if(id >= 0 && id < planet.sectors.size){
            Sector sector = planet.sectors.get(id);
            if(sector != null) return sector;
        }

        Sector last = planet.getLastSector();
        return last != null ? last : planet.getStartSector();
    }

    /**
     * Resolves a sector by preset name, by sector id ({@code 170} or {@code id:170}), by its in-game
     * display name, or by a planet-qualified name such as {@code erekir:onset}.
     */
    public static @Nullable Sector resolve(@Nullable String query){
        Planet planet = planet();
        if(planet == null) return null;
        if(query == null || query.trim().isEmpty()) return defaultSector();

        String raw = Strings.stripColors(query).trim();

        //menus append the sector state, e.g. "遗迹海岸 已占领"
        for(String key : new String[]{"current", "captured", "launched", "unlaunched"}){
            String suffix = Strings.stripColors("current".equals(key) ? I18n.get("campaign.sector.current") : I18n.get("campaign.sector.status." + key));
            if(suffix != null && !suffix.isEmpty() && raw.endsWith(suffix)){
                raw = raw.substring(0, raw.length() - suffix.length()).trim();
                break;
            }
        }
        String lower = raw.toLowerCase(Locale.ROOT);

        //optional "planet:" prefix
        int colon = lower.indexOf(':');
        if(colon > 0){
            String prefix = lower.substring(0, colon);
            //ContentLoader#getByName is an exact ObjectMap lookup on content.name, so a camel-cased mod
            //planet ("MyPlanet") was unreachable through the lower-cased prefix: try the original text
            //first and only fall back to the lower-cased one
            String originalPrefix = raw.substring(0, Math.min(colon, raw.length()));
            Object found = "id".equals(prefix) ? null : content.getByName(ContentType.planet, originalPrefix);
            if(!(found instanceof Planet)) found = content.getByName(ContentType.planet, prefix);
            if(found instanceof Planet other && other.sectors != null && other.sectors.size > 0){
                planet = other;
                lower = lower.substring(colon + 1);
                raw = raw.substring(raw.indexOf(':') + 1);
            }
        }

        if(lower.startsWith("id:")){
            lower = lower.substring(3);
        }

        //menus show numbered sectors as "#175"
        if(lower.startsWith("#")){
            lower = lower.substring(1);
            raw = raw.substring(1);
        }

        SectorPreset preset = content.sector(lower);
        if(preset != null && preset.planet == planet && preset.sector != null){
            return preset.sector;
        }

        if(Strings.canParsePositiveInt(lower)){
            int id = Strings.parseInt(lower);
            if(id >= 0 && id < planet.sectors.size){
                return planet.sectors.get(id);
            }
        }

        for(SectorPreset other : presets(planet)){
            if(other.localizedName != null && other.localizedName.equalsIgnoreCase(raw)) return other.sector;
            //menu labels follow the client language, so match that too
            if(I18n.content(other).equalsIgnoreCase(raw)) return other.sector;
            if(other.name.equalsIgnoreCase(raw)) return other.sector;
        }

        for(Sector sector : planet.sectors){
            if(sector != null && sector.name() != null && sector.name().equalsIgnoreCase(raw)){
                return sector;
            }
        }

        //partial match: typing "零号" or "ground" should still find it, as long as it is unambiguous
        Sector partial = null;
        int hits = 0;
        for(SectorPreset other : presets(planet)){
            if(other.sector == null) continue;
            if(contains(other.name, lower) || contains(other.localizedName, lower) || contains(I18n.content(other), lower)){
                partial = other.sector;
                if(++hits > 1) return null;
            }
        }

        for(Sector sector : planet.sectors){
            if(sector == null || sector == partial) continue;
            if(contains(sector.name(), lower) || contains(String.valueOf(sector.id), lower)){
                partial = sector;
                if(++hits > 1) return null;
            }
        }

        return hits == 1 ? partial : null;
    }

    private static boolean contains(@Nullable String value, String needle){
        return value != null && !needle.isEmpty() && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    /** @return the campaign rules of the given planet, creating the object when the game has none. */
    public static mindustry.game.CampaignRules campaignRules(@Nullable Planet planet){
        if(planet == null) return new mindustry.game.CampaignRules();
        if(planet.campaignRules == null) planet.campaignRules = new mindustry.game.CampaignRules();
        return planet.campaignRules;
    }

    /**
     * Seeds a planet's campaign rules from the config once.
     *
     * <p>Vanilla keeps {@code CampaignRules} per planet, so the two campaigns can differ; the config
     * values are only defaults for a planet that has never been played. Once seeded, everything reads
     * and writes {@code planet.campaignRules} and the config is left alone.</p>
     */
    private static void ensurePlanetRules(@Nullable Planet planet){
        if(planet == null) return;

        CampaignConfig config = CampaignConfig.data();
        if(config.initializedPlanets.contains(planet.name)) return;

        mindustry.game.CampaignRules rules = campaignRules(planet);

        //only the very first planet inherits the old global config: that keeps the settings the admin
        //already had. Every later planet starts from its own vanilla defaults (Erekir ships fog and
        //RTS AI on) and is then configured independently
        boolean firstPlanet = config.initializedPlanets.isEmpty();
        if(firstPlanet){
            rules.difficulty = difficultyFromConfig(config);
            rules.sectorInvasion = config.ruleSectorInvasion;
            rules.fog = config.ruleFog;
            rules.hideSpawns = config.ruleHideSpawns;
            rules.randomWaveAI = config.ruleRandomWaveAI;
            rules.rtsAI = config.ruleRtsAI;
            rules.pauseDisabled = config.rulePauseDisabled;
            rules.clearSectorOnLose = config.clearSectorOnLose;
        }

        if(!config.planetReactorExplosions.containsKey(planet.name)){
            config.planetReactorExplosions.put(planet.name, config.ruleReactorExplosions);
        }

        config.initializedPlanets.add(planet.name);
        CampaignConfig.save();

        try{
            planet.saveRules();
        }catch(Throwable ignored){
            //persisting is best effort; the in-memory rules are what the running game uses
        }
    }

    private static mindustry.game.Difficulty difficultyFromConfig(CampaignConfig config){
        for(mindustry.game.Difficulty value : mindustry.game.Difficulty.all){
            if(value.name().equalsIgnoreCase(config.difficulty)) return value;
        }
        return mindustry.game.Difficulty.normal;
    }

    /** @return the difficulty of the current planet (before any planet is played: the config seed). */
    public static mindustry.game.Difficulty difficulty(){
        Planet planet = planet();
        if(planet == null) return difficultyFromConfig(CampaignConfig.data());

        ensurePlanetRules(planet);
        mindustry.game.Difficulty value = campaignRules(planet).difficulty;
        return value == null ? mindustry.game.Difficulty.normal : value;
    }

    /** @return {@code reactorExplosions} for a planet; it lives on Rules only, so it is kept here. */
    public static boolean reactorExplosions(@Nullable Planet planet){
        if(planet == null) return CampaignConfig.data().ruleReactorExplosions;

        ensurePlanetRules(planet);
        Boolean value = CampaignConfig.data().planetReactorExplosions.get(planet.name);
        return value == null || value;
    }

    /**
     * Applies the planet's own campaign rules to the running rules object, which is what the vanilla
     * difficulty dialog does. The config is no longer copied in on every call: that is what made the
     * two campaigns share one set of rules.
     */
    public static void applyCampaignRules(@Nullable Planet planet){
        if(planet == null) return;

        ensurePlanetRules(planet);
        mindustry.game.CampaignRules rules = campaignRules(planet);

        if(state.rules != null){
            rules.apply(planet, state.rules);
            //reactors only explode when this is on; it defaults to true but a sector save can carry false,
            //and CampaignRules has no field for it - it lives on Rules only
            state.rules.reactorExplosions = reactorExplosions(planet);
        }
    }

    /** Sets the current planet's difficulty by name. @return it, or null when the name is unknown. */
    public static @Nullable mindustry.game.Difficulty setDifficulty(String name){
        mindustry.game.Difficulty found = null;
        for(mindustry.game.Difficulty value : mindustry.game.Difficulty.all){
            if(value.name().equalsIgnoreCase(name)){
                found = value;
                break;
            }
        }
        if(found == null) return null;

        Planet planet = planet();
        if(planet == null) return null;

        ensurePlanetRules(planet);
        campaignRules(planet).difficulty = found;
        CampaignConfig.data().difficulty = found.name();

        try{
            planet.saveRules();
        }catch(Throwable ignored){
            //best effort
        }

        applyCampaignRules(planet);
        return found;
    }

    /** @return the new value, or null when the rule name is unknown. */
    public static @Nullable Boolean toggleRule(String name, @Nullable Boolean force){
        Planet planet = planet();
        if(planet == null) return null;

        ensurePlanetRules(planet);
        mindustry.game.CampaignRules rules = campaignRules(planet);
        boolean value = force != null ? force : !currentRule(name);

        switch(name.toLowerCase(Locale.ROOT)){
            case "invasion", "sectorinvasion" -> rules.sectorInvasion = value;
            case "fog" -> rules.fog = value;
            case "hidespawns" -> rules.hideSpawns = value;
            case "randomwaveai" -> rules.randomWaveAI = value;
            case "rtsai" -> rules.rtsAI = value;
            case "pausedisabled" -> rules.pauseDisabled = value;
            case "clearonlose", "clear" -> rules.clearSectorOnLose = value;
            case "reactorexplosions", "reactor" -> CampaignConfig.data().planetReactorExplosions.put(planet.name, value);
            default -> {
                return null;
            }
        }

        CampaignConfig.save();
        try{
            planet.saveRules();
        }catch(Throwable ignored){
            //best effort
        }

        applyCampaignRules(planet);
        return value;
    }

    /** @return the current value of a campaign rule flag on the current planet. */
    public static boolean currentRule(String name){
        Planet planet = planet();
        if(planet == null) return fallbackRule(name);

        ensurePlanetRules(planet);
        mindustry.game.CampaignRules rules = campaignRules(planet);
        return switch(name.toLowerCase(Locale.ROOT)){
            case "invasion", "sectorinvasion" -> rules.sectorInvasion;
            case "fog" -> rules.fog;
            case "hidespawns" -> rules.hideSpawns;
            case "randomwaveai" -> rules.randomWaveAI;
            case "rtsai" -> rules.rtsAI;
            case "pausedisabled" -> rules.pauseDisabled;
            case "clearonlose", "clear" -> rules.clearSectorOnLose;
            case "reactorexplosions", "reactor" -> reactorExplosions(planet);
            default -> false;
        };
    }

    /** @return the config seed value, used before any planet is being played. */
    private static boolean fallbackRule(String name){
        CampaignConfig config = CampaignConfig.data();
        return switch(name.toLowerCase(Locale.ROOT)){
            case "invasion", "sectorinvasion" -> config.ruleSectorInvasion;
            case "fog" -> config.ruleFog;
            case "hidespawns" -> config.ruleHideSpawns;
            case "randomwaveai" -> config.ruleRandomWaveAI;
            case "rtsai" -> config.ruleRtsAI;
            case "pausedisabled" -> config.rulePauseDisabled;
            case "clearonlose", "clear" -> config.clearSectorOnLose;
            case "reactorexplosions", "reactor" -> config.ruleReactorExplosions;
            default -> false;
        };
    }

    /** @return whether a campaign rule flag name exists. */
    public static boolean isRule(String name){
        return switch(name.toLowerCase(Locale.ROOT)){
            case "invasion", "sectorinvasion", "fog", "hidespawns", "randomwaveai", "rtsai", "pausedisabled",
                 "clearonlose", "clear", "reactorexplosions", "reactor" -> true;
            default -> false;
        };
    }

    /** @return a short, human readable description of a sector's progress. */
    public static String statusOf(@Nullable Sector sector){
        if(sector == null) return "unknown";
        if(sector == current() && playing()) return "playing";
        if(sector.hasBase()) return sector.info.wasCaptured ? "captured" : "base";
        if(sector.info != null && sector.info.wasCaptured) return "cleared";
        if(sector.isShielded()) return "shielded";
        if(canEnter(sector)) return "available";
        return "locked";
    }

    /**
     * Mirrors the vanilla "may this sector be launched at" rule
     * ({@code PlanetDialog#canSelect}, sector-launch mode): shielded sectors are closed, sectors with a
     * base or the planet start sector are always open, preset sectors need their tech node unlocked, and
     * numbered sectors follow {@code PlanetGenerator#allowLanding}.
     */
    public static boolean canEnter(@Nullable Sector sector){
        if(sector == null) return false;

        Planet planet = sector.planet;
        if(planet == null || planet.generator == null) return false;
        if(sector.isShielded()) return false;
        if(sector.hasBase() || sector.id == planet.startSector) return true;

        SectorPreset preset = presetOf(sector);
        //PlanetDialog#isLocked: a preset with an unlock node cannot be played until it is unlocked,
        //which for sector presets means its SectorComplete objective (the gate sector) is met.
        //canSelect() alone is only about picking the sector in the planet view, not about playing it.
        if(preset != null && preset.techNode != null && preset.locked() && !sector.hasBase()) return false;

        if(preset != null && preset.requireUnlock){
            mindustry.content.TechTree.TechNode node = preset.techNode;
            return preset.unlocked() || node == null || node.parent == null
                || (node.parent.content.unlocked()
                    && (!(node.parent.content instanceof SectorPreset parent) || parent.sector.hasBase()));
        }

        return planet.generator.allowLanding(sector);
    }

    /**
     * @return true when the sector should be shown as a plain number ("#24") rather than by name.
     *
     * <p>A preset does not imply a campaign map: community submissions are presets with a slug name
     * and no localization ({@code SectorPreset#localizedName} falls back to the slug), and they carry
     * no tech node. Those slots behave like numbered sectors - they are not part of the campaign chain
     * - so the pickers label them by id.</p>
     */
    public static boolean isNumbered(@Nullable Sector sector){
        if(sector == null) return false;
        mindustry.type.SectorPreset preset = presetOf(sector);
        if(preset == null) return true;
        if(preset.techNode != null) return false;

        String localized = preset.localizedName;
        return localized == null || localized.isEmpty() || localized.equals(preset.name);
    }

    /** @return the reason entering is blocked ("shielded"/"locked"), or an empty string when it is allowed. */
    public static String lockReason(@Nullable Sector sector){
        if(sector == null) return "locked";
        if(canEnter(sector)) return "";
        return sector.isShielded() ? "shielded" : "locked";
    }

    /**
     * Clears {@code SectorInfo#spawnPosition} so the next generation picks a spawn marker again.
     *
     * @param selector null for the current sector, "all" for every sector of the current planet,
     *                 otherwise anything {@link #resolve} understands
     * @return how many sectors were cleared
     */
    public static int clearSpawnPositions(@Nullable String selector){
        int count = 0;

        if(selector == null || selector.trim().isEmpty()){
            Sector current = current();
            if(current != null){
                current.info.spawnPosition = 0;
                current.saveInfo();
                count = 1;
            }
            return count;
        }

        Planet planet = planet();
        if(planet == null) return 0;

        for(Sector sector : planet.sectors){
            if(sector == null) continue;

            if(!"all".equalsIgnoreCase(selector)){
                Sector target = resolve(selector);
                if(target != sector) continue;
            }

            sector.info.spawnPosition = 0;
            sector.saveInfo();
            count ++;
        }

        return count;
    }
    // ---------------------------------------------------------------- launch hints

    /**
     * @return the sector a player has to launch from to reach this one, or null when there is none.
     *         Vanilla pads reach a numbered sector from a neighbouring sector that has a base, so when
     *         none has one yet the hint points at the unlocked neighbour to play first.
     */
    public static @Nullable Sector launchSource(@Nullable Sector target){
        if(target == null || target.planet == null) return null;

        for(Sector near : target.near()){
            if(near != null && near != target && near.hasBase()) return near;
        }

        for(Sector near : target.near()){
            if(near == null || near == target) continue;
            if(near.preset == null) continue;
            if(canEnter(near)) return near;
        }

        return null;
    }

    /**
     * @return a localized hint for a locked sector: what is actually missing from the tech tree, or -
     *         when nothing is missing - which neighbouring sector to launch from
     */
    public static String launchHint(@Nullable Sector target){
        if(target == null || canEnter(target)) return "";

        //a preset sector is gated by its tech node; that is the real reason, the launch route is only
        //how you get there once it is unlocked
        SectorPreset registeredPreset = presetOf(target);
        if(registeredPreset != null){
            Seq<String> missing = ResearchService.missingObjectives(registeredPreset.techNode);
            if(!missing.isEmpty()){
                return I18n.get("campaign.hint.missing", missing.toString(", "));
            }
        }

        Sector source = launchSource(target);
        return source == null ? I18n.get("campaign.hint.no-launcher")
            : I18n.get("campaign.hint.launcher", source.name());
    }

    // ---------------------------------------------------------------- life cycle

    /** Saves the current sector (if any), then loads or generates the given one and hosts it. */
    public static void enter(@Nullable Sector sector) throws CampaignException{
        enter(sector, false, false);
    }

    /**
     * @param fresh if true, the sector save data is discarded and the sector is generated again.
     */
    public static void enter(@Nullable Sector sector, boolean fresh) throws CampaignException{
        enter(sector, fresh, false);
    }

    /**
     * @param force skip the vanilla sector-unlock check; used by console commands and by admins when
     *              {@code adminBypassLock} is enabled.
     */
    public static void enter(@Nullable Sector sector, boolean fresh, boolean force) throws CampaignException{
        enter(null, sector, fresh, force);
    }

    /** Convenience overload for player-triggered launches (prompt applies). */
    public static void enter(@Nullable Player initiator, @Nullable Sector sector) throws CampaignException{
        enter(initiator, sector, false, false);
    }

    /** A launch that waits for the player to confirm the core/cargo in the launch dialog. */
    public static class PendingLaunch{
        public final Sector sector;
        public final boolean fresh, force;

        public PendingLaunch(Sector sector, boolean fresh, boolean force){
            this.sector = sector;
            this.fresh = fresh;
            this.force = force;
        }
    }

    /**
     * Entry point with the player that triggered it. When the sector has no save yet it will be
     * generated, so the initiator is asked for the launch configuration first (vanilla shows
     * {@code LaunchLoadoutDialog} at this point); the generation runs from
     * {@link top.colorgarden.command.LaunchPanel} once confirmed.
     */
    public static void enter(@Nullable Player initiator, @Nullable Sector sector, boolean fresh, boolean force) throws CampaignException{
        //diagnostic: shows exactly why the launch dialog is shown or skipped
        boolean launchSetup = sector != null && (needsGeneration(sector) || !sector.hasBase());

        Log.info("[CampaignServer] launch: initiator=@ prompt=@ needsGeneration=@ hasBase=@ sector=@", initiator == null ? "-" : initiator.plainName(), CampaignConfig.data().promptLaunch, sector != null && needsGeneration(sector), sector != null && sector.hasBase(), sector == null ? "-" : sector.name());

        //a vote, the automatic startup or a console command has no player to ask: the switch runs with
        //the launch configuration that is already selected instead of waiting for an admin to confirm
        if(initiator == null){
            enterInternal(sector, fresh, force);
            return;
        }

        //a sector without a standing base will be set up from scratch, so ask for the configuration
        if(CampaignConfig.data().promptLaunch && launchSetup){
            top.colorgarden.command.LaunchPanel.show(initiator, new PendingLaunch(sector, fresh, force));
            return;
        }

        enterInternal(sector, fresh, force);
    }

    /** Runs a launch that was confirmed in the dialog. */
    public static void enterNow(PendingLaunch launch){
        try{
            enterInternal(launch.sector, launch.fresh, launch.force);
        }catch(CampaignException e){
            Call.sendMessage("[scarlet]" + e.getMessage());
        }catch(Throwable t){
            //enterInternal declares only CampaignException, but the steps after the generation (rules,
            //config write, pad links) can still throw; without this the panel callback swallowed it
            Log.err("[CampaignServer] " + I18n.get("campaign.log.start-failed", launch.sector.name()),
                Strings.getSimpleMessage(t));
            Call.sendMessage("[scarlet]" + I18n.get("campaign.error.start-failed",
                launch.sector.name(), Strings.getSimpleMessage(t)));
        }
    }

    /** Copies the sector save aside before it is regenerated, so a lost base can be recovered. */
    private static void preserveSave(Sector sector){
        try{
            if(sector == null || sector.save == null || sector.save.file == null) return;
            if(!sector.save.file.exists()) return;

            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new java.util.Date());
            arc.files.Fi copy = sector.save.file.parent().child(sector.save.file.nameWithoutExtension() + ".lost-" + stamp + ".msav");
            sector.save.file.copyTo(copy);

            Log.info("[CampaignServer] " + I18n.get("campaign.log.save-preserved", copy.name()));
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.core.save-failed", Strings.getSimpleMessage(t)));
        }
    }

    /** @return an online admin, or the first online player, or null when nobody is online. */
    private static @Nullable Player firstAdminOnline(){
        Player fallback = null;

        for(Player player : Groups.player){
            if(player == null || player.con == null) continue;
            if(player.admin) return player;
            if(fallback == null) fallback = player;
        }

        return fallback;
    }

    /**
     * Throws when the origin sector cannot pay for the launch.
     *
     * <p>Vanilla charges twice ({@code PlanetDialog#launch}): {@code loadout.requirements()} for the
     * blocks the blueprint places, then {@code universe.getLaunchResources()} for the carried cargo.
     * Requiring only the cargo let a launch place an expensive blueprint for free, and a blueprint of
     * a modded core — those often declare no requirements at all — silently cost nothing.</p>
     */
    private static void requireCargo(@Nullable Sector origin, Sector target) throws CampaignException{
        if(origin == null || origin == target) return;
        //planets that do not allow a launch loadout (Erekir) never carry core items, so demanding
        //them would abort every launch there with "库存不足"
        if(!target.allowLaunchLoadout()) return;
        if(!needsGeneration(target) && target.hasBase()) return;

        Seq<String> missing = new Seq<>();

        //the blueprint's own blocks first, exactly like vanilla
        mindustry.type.ItemSeq blueprintCost = LaunchCargo.requirements();
        for(mindustry.type.ItemStack stack : blueprintCost.toArray()){
            int have = LaunchCargo.available(stack.item);
            if(have < stack.amount){
                missing.add(stack.item.localizedName + " " + have + "/" + stack.amount);
            }
        }

        arc.struct.Seq<mindustry.type.ItemStack> cargo = LaunchCargo.current();
        for(mindustry.type.ItemStack stack : cargo){
            int have = LaunchCargo.available(stack.item);
            //the blueprint already consumed part of the stock, so the cargo needs what is left
            int spent = blueprintCost.get(stack.item);
            if(have - spent < stack.amount){
                missing.add(stack.item.localizedName + " " + Math.max(0, have - spent) + "/" + stack.amount);
            }
        }

        if(!missing.isEmpty()){
            throw new CampaignException(I18n.get("campaign.cargo.insufficient", Strings.join(", ", missing)));
        }
    }
    /**
     * A save without a core is normally a lost sector, but it can also be a save that was written
     * after a bad regeneration. Before throwing the world away, try the rotated backup: if it still
     * has cores, put it back as the canonical save.
     *
     * @return true when the backup was restored and the world should be reloaded
     */
    private static boolean restoreFromBackup(Sector sector){
        try{
            Fi canonical = sectorFile(sector);
            Fi backup = canonical.parent().child(canonical.nameWithoutExtension() + ".msav-backup.msav");
            if(!backup.exists() || backup.length() == 0) return false;

            preserveSave(sector);
            backup.copyTo(canonical);

            Log.warn("[CampaignServer] " + I18n.get("campaign.log.backup-restored", sector.name(), backup.name()));
            return true;
        }catch(Throwable t){
            Log.err("[CampaignServer] backup restore failed: " + Strings.getSimpleMessage(t));
            return false;
        }
    }
    /**
     * Vanilla's recovery for a sector that was lost while {@code clearSectorOnLose} is off
     * ({@code Control#playSector}): the loaded world is only used as a source of surviving buildings,
     * then the sector is generated again and those buildings are restored as derelicts.
     *
     * @return true when the sector was rebuilt
     */
    private static boolean recoverLostSector(Sector sector){
        try{
            int spawnPos = sector.info.spawnPosition;
            mindustry.world.Tile spawn = spawnPos != 0 ? world.tile(spawnPos) : null;
            if(spawn == null) return false;

            //1. the core has to exist for SectorDamage to path towards it
            spawn.setBlock(sector.planet.defaultCore, state.rules.defaultTeam);

            //2. simulate the loss: everything along the enemy paths is destroyed
            try{
                mindustry.maps.SectorDamage.apply(1f);
            }catch(Throwable t){
                Log.warn("[CampaignServer] " + I18n.get("campaign.log.damage-skipped", Strings.getSimpleMessage(t)));
            }

            //3. remember what is left; the objects stay usable after logic.reset()
            arc.struct.Seq<mindustry.gen.Building> previousBuildings = new arc.struct.Seq<>();
            for(mindustry.gen.Building build : state.rules.defaultTeam.data().buildings) previousBuildings.add(build);

            arc.struct.Seq<mindustry.gen.Building> previousDerelicts = new arc.struct.Seq<>();
            for(mindustry.gen.Building build : mindustry.game.Team.derelict.data().buildings) previousDerelicts.add(build);

            arc.struct.Seq<mindustry.game.Teams.BlockPlan> previousPlans = new arc.struct.Seq<>();
            for(mindustry.game.Teams.BlockPlan plan : state.rules.defaultTeam.data().plans) previousPlans.add(plan);

            //4. throw the damaged world away and generate a clean one, core at the old position; the
            //buildings are restored inside beforePlay, exactly like vanilla Control#playSector, so
            //logic.play() registers them instead of leaving them unowned
            logic.reset();
            final arc.struct.Seq<mindustry.gen.Building> restoreBuildings = previousBuildings;
            final arc.struct.Seq<mindustry.gen.Building> restoreDerelicts = previousDerelicts;
            final arc.struct.Seq<mindustry.game.Teams.BlockPlan> restorePlans = previousPlans;

            createSector(sector, null, () -> {
                //the generator placed its own derelicts; drop them, the old ones are restored below
                arc.struct.Seq<mindustry.gen.Building> generatedDerelicts = new arc.struct.Seq<>();
                for(mindustry.gen.Building generated : mindustry.game.Team.derelict.data().buildings){
                    generatedDerelicts.add(generated);
                }
                for(mindustry.gen.Building generated : generatedDerelicts){
                    if(generated.tile != null) generated.tile.remove();
                }

                for(mindustry.gen.Building build : restoreDerelicts){
                    mindustry.world.Tile tile = world.tile(build.tileX(), build.tileY());
                    if(tile != null && tile.build == null && mindustry.world.Build.validPlace(build.block, mindustry.game.Team.derelict,
                        build.tileX(), build.tileY(), build.rotation, false, false)){
                        tile.setBlock(build.block, mindustry.game.Team.derelict, build.rotation, () -> build);
                    }
                }

                //the old power graphs point at deleted tiles
                for(mindustry.gen.Building build : restoreBuildings){
                    if(build.power != null){
                        build.power.graph = new mindustry.world.blocks.power.PowerGraph();
                        build.power.links.clear();
                    }
                }

                //surviving buildings come back as derelicts: config and health kept, but ruined
                for(mindustry.gen.Building build : restoreBuildings){
                    mindustry.world.Tile tile = world.tile(build.tileX(), build.tileY());
                    if(tile != null && tile.build == null && mindustry.world.Build.validPlace(build.block, state.rules.defaultTeam,
                        build.tileX(), build.tileY(), build.rotation, false, false)){
                        build.addPlan(false, true);
                        tile.setBlock(build.block, state.rules.defaultTeam, build.rotation, () -> build);
                        build.changeTeam(mindustry.game.Team.derelict);
                        build.dropped();
                    }
                }

                for(mindustry.gen.Building build : restoreBuildings){
                    if(build.isValid()) build.updateProximity();
                }

                //plans that do not already have the block at their position are carried over
                for(mindustry.game.Teams.BlockPlan plan : restorePlans){
                    mindustry.gen.Building build = world.build(plan.x, plan.y);
                    if(!(build != null && build.block == plan.block && build.tileX() == plan.x && build.tileY() == plan.y)){
                        state.rules.defaultTeam.data().plans.add(plan);
                    }
                }
            });

            //vanilla applies the launch loadout after the sector is running, so the selected core
            //blueprint is placed on top of the rebuilt ruins
            if(CampaignConfig.data().blueprintOnRebuild) applyCoreBlueprint(sector, null);

            saveSector(sector);
            Log.info("[CampaignServer] " + I18n.get("campaign.log.sector-recovered", sector.name(), previousBuildings.size));
            return true;
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.sector-recover-failed", sector.name(), Strings.getSimpleMessage(t)));
            return false;
        }
    }

    /** @return true when entering this sector would generate it instead of loading a save. */
    public static boolean needsGeneration(@Nullable Sector sector){
        if(sector == null) return false;
        return sector.save == null || sector.save.file == null || !sector.save.file.exists();
    }

    private static void enterInternal(@Nullable Sector sector, boolean fresh, boolean force) throws CampaignException{
        if(net.client()){
            throw new CampaignException(I18n.get("campaign.msg.server-only"));
        }
        if(sector == null){
            throw new CampaignException(I18n.get("campaign.msg.no-sector-hint"));
        }

        Sector previous = current();

        if(!force && sector != previous && CampaignConfig.data().enforceSectorUnlock){
            String reason = lockReason(sector);
            if(!reason.isEmpty()){
                throw new CampaignException(I18n.get("campaign.error.sector-" + reason, sector.name()));
            }
        }

        //vanilla switches maps through a WorldReloader: it clears the units, sends worldDataBegin to
        //every client before the load and world+assets afterwards. Doing it by hand leaves clients on
        //the old map (no world begin packet, no unit reset), so use the vanilla object itself.
        //the sector's stored item counts are a snapshot taken by the last save; refresh them first so
        //the cargo check, the max button and the deduction all see what the core really holds
        refreshSectorInfo(previous);

        //a launch that has to build a new base costs the configured cargo; refuse it when the origin
        //sector cannot pay, instead of silently arriving empty-handed
        requireCargo(previous, sector);

        //save BEFORE the reloader starts: begin() resets the world, and a save after that is
        //silently skipped because the game is already in the menu state
        //
        //deleteSaveData() nulls the slot when a loss wiped the sector on purpose (clearSectorOnLose);
        //saving here would recreate exactly the file the loss handler removed. The check is on the slot
        //rather than on state.gameOver because the loss handler itself saves the ruins of a sector that
        //was NOT wiped, and a blanket game-over guard made that save fail.
        if(previous != null && !(fresh && previous == sector) && (previous.save != null || previous.info.hasCore)){
            saveCurrent();
        }

        boolean syncClients = net.server() && Groups.player.size() > 0 && CampaignConfig.data().resyncClients;
        mindustry.net.WorldReloader reloader = syncClients ? new mindustry.net.WorldReloader() : null;
        if(reloader != null) reloader.begin();



        try{
            startSector(sector, fresh, previous);
        }catch(CampaignException e){
            //don't leave the server with an empty world if the new sector cannot be opened
            if(previous != null && previous != sector){
                Log.warn("[CampaignServer] " + I18n.get("campaign.log.switch-failed-recover", sector.name(), previous.name()));
                try{
                    startSector(previous, false, null);
                }catch(Throwable ignored){
                    Log.err("[CampaignServer] " + I18n.get("campaign.log.recover-failed"), ignored);
                }
            }
            //begin() already reset the world and told every client to clear its map, so end() has to run
            //here as well: bailing out without it left every client stuck on the loading screen while the
            //server kept running an empty world
            if(reloader != null) reloader.end();
            throw e;
        }catch(RuntimeException e){
            //anything the generator, the launch event or the config write threw would otherwise escape
            //with the reloader still open for exactly the same reason
            if(reloader != null) reloader.end();
            throw e;
        }

        //a pad link that crosses planets can never transfer anything; drop it defensively
        int cleaned = sanitizeLaunchLinks(sector.planet);
        if(cleaned > 0){
            Log.info("[CampaignServer] " + I18n.get("campaign.log.links-cleaned", cleaned, sector.planet.localizedName));
        }

        //launch/landing pads of both ends need fresh import statistics
        sector.info.refreshImportRates(sector.planet);
        if(sector.info.destination != null){
            sector.info.destination.info.refreshImportRates(sector.planet);
        }

        //vanilla runs this from the client on every capture/unlock; a server has to do it itself
        int autoUnlocked = ResearchService.checkAutoUnlocks();
        if(autoUnlocked > 0){
            Log.info("[CampaignServer] " + I18n.get("campaign.log.auto-unlocked", autoUnlocked));
        }

        //the API tag has to be in the rules before the world is sent to any client
        CampaignNetwork.updateServerTag();

        if(!net.server()){
            netServer.openServer();
        }else if(reloader != null){
            //sends the new world (and its assets) to every player and respawns their units
            reloader.end();
        }

        //tell API clients (client mods) about the new sector
        CampaignNetwork.pushInfoToAll();
    }

    /** Cached reflective handles for the physics body count; null until first use. */
    private static java.lang.reflect.Field physicsArrayField, physicsBodiesField;

    /**
     * @return how many bodies the physics world currently holds, or -1 when it cannot be read.
     *
     * <p>The process keeps its worlds in a private array, and each world its bodies in a private Seq;
     * there is no public accessor, so this reads them reflectively and caches the handles.</p>
     */
    public static int physicsBodyCount(){
        try{
            if(mindustry.Vars.asyncCore == null || mindustry.Vars.asyncCore.processes == null) return -1;

            for(mindustry.async.AsyncProcess process : mindustry.Vars.asyncCore.processes){
                if(!(process instanceof mindustry.async.PhysicsProcess)) continue;

                if(physicsArrayField == null){
                    physicsArrayField = mindustry.async.PhysicsProcess.class.getDeclaredField("physics");
                    physicsArrayField.setAccessible(true);
                }

                Object[] worlds = (Object[])physicsArrayField.get(process);
                if(worlds == null) return 0;

                int total = 0;
                for(Object world : worlds){
                    if(world == null) continue;
                    if(physicsBodiesField == null){
                        physicsBodiesField = world.getClass().getDeclaredField("bodies");
                        physicsBodiesField.setAccessible(true);
                    }
                    Object bodies = physicsBodiesField.get(world);
                    if(bodies instanceof arc.struct.Seq<?> seq) total += seq.size;
                }

                return total;
            }
        }catch(Throwable ignored){
            //an unreadable field only costs the diagnostics
        }

        return -1;
    }

    /** Cached handles for the targeted purge. */
    private static java.lang.reflect.Field refsField, refBodyField;
    private static java.lang.reflect.Method bodyRemoveMethod;

    /**
     * Removes physics bodies that no live unit references, without touching the bodies of live units.
     *
     * <p>This is the safe cleanup: a full {@link #resetPhysics()} drops the collision state of every
     * unit (which lets them overlap), while removing only unreferenced bodies leaves the live ones
     * untouched.</p>
     *
     * <p><b>The physics step runs on {@code Vars.mainExecutor}, not on the main thread.</b>
     * {@code PhysicsProcess#begin} submits {@code PhysicsWorld#update} to the executor as soon as
     * {@code state.isPlaying()}, and {@code Trigger.update} runs after that submission. Mutating
     * {@code bodies} from here while that task iterates them is a data race: the worker reads a slot
     * that was just compacted away, gets {@code null} and throws, which takes down the whole main loop
     * and makes systemd restart the server. The purge therefore refuses to run while the simulation is
     * playing — pause first (an admin pause or {@code campaign-sim pause}), or let the sector change
     * rebuild the world instead.</p>
     *
     * @return how many stale bodies were removed, -1 when the internals could not be read, -2 when the
     *         simulation is running (nothing was touched)
     */
    public static int purgeStalePhysicsBodies(){
        //a running simulation has physics tasks in flight on the executor; only touch the lists when idle
        if(mindustry.Vars.state != null && mindustry.Vars.state.isPlaying()){
            return -2;
        }

        try{
            if(mindustry.Vars.asyncCore == null || mindustry.Vars.asyncCore.processes == null) return -1;

            mindustry.async.PhysicsProcess process = null;
            for(mindustry.async.AsyncProcess candidate : mindustry.Vars.asyncCore.processes){
                if(candidate instanceof mindustry.async.PhysicsProcess physics){
                    process = physics;
                    break;
                }
            }
            if(process == null) return -1;

            if(refsField == null){
                refsField = mindustry.async.PhysicsProcess.class.getDeclaredField("refs");
                refsField.setAccessible(true);
            }
            if(physicsArrayField == null){
                physicsArrayField = mindustry.async.PhysicsProcess.class.getDeclaredField("physics");
                physicsArrayField.setAccessible(true);
            }

            Object refsObject = refsField.get(process);
            if(!(refsObject instanceof arc.struct.Seq<?> refs)) return -1;

            //identity set of the bodies that live units still own
            arc.struct.ObjectSet<Object> live = new arc.struct.ObjectSet<>();
            for(Object ref : refs){
                if(ref == null) continue;
                if(refBodyField == null){
                    refBodyField = ref.getClass().getDeclaredField("body");
                    refBodyField.setAccessible(true);
                }
                Object body = refBodyField.get(ref);
                if(body != null) live.add(body);
            }

            Object[] worlds = (Object[])physicsArrayField.get(process);
            if(worlds == null) return 0;

            int removed = 0;
            for(Object world : worlds){
                if(world == null) continue;
                if(physicsBodiesField == null){
                    physicsBodiesField = world.getClass().getDeclaredField("bodies");
                    physicsBodiesField.setAccessible(true);
                }
                Object bodiesObject = physicsBodiesField.get(world);
                if(!(bodiesObject instanceof arc.struct.Seq<?> bodies)) continue;

                //copy first: removing while iterating the same Seq skips entries
                arc.struct.Seq<Object> snapshot = new arc.struct.Seq<>();
                for(Object body : bodies) snapshot.add(body);

                for(Object body : snapshot){
                    if(body == null || live.contains(body)) continue;

                    if(bodyRemoveMethod == null){
                        for(java.lang.reflect.Method method : world.getClass().getDeclaredMethods()){
                            if(method.getName().equals("remove") && method.getParameterCount() == 1){
                                bodyRemoveMethod = method;
                                bodyRemoveMethod.setAccessible(true);
                                break;
                            }
                        }
                    }
                    if(bodyRemoveMethod == null) return removed;

                    bodyRemoveMethod.invoke(world, body);
                    removed ++;
                }
            }

            return removed;
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.physics-purge-failed",
                Strings.getSimpleMessage(t)));
            return -1;
        }
    }

    /**
     * Logs a warning when the physics world holds far more bodies than there are units.
     *
     * <p>Report only: nothing is removed here. Touching the body list on a timer risks racing the
     * physics thread, and the admin decides when to run {@code campaign-purgephysics} (which itself
     * requires a paused simulation) or {@code campaign-fixphysics}.</p>
     *
     * @return the reported body count, or -1 when it could not be read or the level is fine
     */
    public static int reportPhysicsLeak(){
        int bodies = physicsBodyCount();
        if(bodies < 0 || mindustry.gen.Groups.unit == null) return -1;

        int units = mindustry.gen.Groups.unit.size();
        if(bodies <= Math.max(50, units * 4 + 20)) return -1;

        Log.warn("[CampaignServer] " + I18n.get("campaign.log.physics-leak", bodies, units));
        return bodies;
    }

    /**
     * Rebuilds the physics world from the live units.
     *
     * <p>Mindustry creates a physics body per unit but only removes it when the unit changes collision
     * layer; a unit that simply despawns can leave its body in the collision quadtree. Mass spawns (the
     * wave skip, a big attack) therefore leave tens of thousands of stale bodies, and the server spends
     * seconds per frame intersecting them: it drops to 0.5 tps with an otherwise idle CPU.</p>
     *
     * <p>This is deliberately <b>not</b> run on a timer: dropping the bodies of live units restarts
     * their collision state, which lets them overlap. It runs on sector load, where the previous
     * world's bodies are stale anyway, and on demand through {@code campaign-fixphysics}.</p>
     *
     * @return how many physics processes were rebuilt
     */
    public static int resetPhysics(){
        int rebuilt = 0;

        try{
            if(mindustry.Vars.asyncCore != null && mindustry.Vars.asyncCore.processes != null){
                for(mindustry.async.AsyncProcess process : mindustry.Vars.asyncCore.processes){
                    if(process instanceof mindustry.async.PhysicsProcess physics){
                        physics.reset();
                        physics.init();
                        rebuilt ++;
                    }
                }
            }

            if(mindustry.gen.Groups.unit != null){
                for(mindustry.gen.Unit unit : mindustry.gen.Groups.unit){
                    unit.hasPhysicsRef(false);
                }
            }
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.physics-reset-failed",
                Strings.getSimpleMessage(t)));
        }

        return rebuilt;
    }

    /** @return true when losing this sector must discard it ({@code clearSectorOnLose} of that planet). */
    public static boolean lostClears(Sector sector){
        if(sector == null || sector.planet == null) return CampaignConfig.data().clearSectorOnLose;

        ensurePlanetRules(sector.planet);
        return sector.planet.clearSectorOnLose || campaignRules(sector.planet).clearSectorOnLose;
    }
    /** Loads the sector save or generates the sector, then makes it the active one. */
    private static void startSector(Sector sector, boolean fresh, @Nullable Sector origin) throws CampaignException{
        logic.reset();

        boolean loaded = !fresh && loadSectorSave(sector);
        Log.info("[CampaignServer] enter @: loaded=@ cores=@", sector.name(), loaded, loaded ? state.rules.defaultTeam.cores().size : -1);

        //a backup is only a corruption fallback: it must never replace the vanilla lost-sector flow,
        //otherwise a sector that lost its core silently rolls back to the backup instead of being rebuilt
        if(!loaded && !fresh && sectorFile(sector).exists() && restoreFromBackup(sector)){
            loaded = loadSectorSave(sector);
            Log.info("[CampaignServer] enter @ after backup: loaded=@ cores=@", sector.name(), loaded, loaded ? state.rules.defaultTeam.cores().size : -1);
        }

        if(loaded && state.rules.defaultTeam.cores().isEmpty() && !lostClears(sector)){
            //vanilla Control#playSector: the old save is only read to collect the surviving buildings,
            //then the sector is rebuilt from the generator and those buildings are dropped back in as
            //derelicts, so a lost base looks ruined instead of surviving intact
            Log.warn("[CampaignServer] " + I18n.get("campaign.log.sector-no-core-kept", sector.name()));
            if(recoverLostSector(sector)){
                //a sector that was lost stays paused until an admin decides what to do
                top.colorgarden.core.CampaignHooks.setPauseIntent(true);
                sector.info.hasCore = true;
                sector.saveInfo();
                state.set(State.playing);
                return;
            }

            //recoverLostSector already ran logic.reset() before it tried to rebuild, so the world is
            //0x0 by the time it reports failure: there is no world left to keep and no tile to put a
            //core on. Forcing State.playing here only produced a "playing" server with an empty map and
            //a sector marked as having no core, so refuse the entry and let enterInternal fall back to
            //the sector the player came from.
            throw new CampaignException(I18n.get("campaign.error.sector-recover-failed", sector.name()));
        }

        if(loaded && state.rules.defaultTeam.cores().isEmpty()){
            Log.info("[CampaignServer] " + I18n.get("campaign.log.sector-no-core", sector.name()));
            //keep the abandoned save instead of letting the regeneration overwrite it silently
            preserveSave(sector);
            logic.reset();
            loaded = false;
        }

        if(!loaded){
            if(fresh){
                //deleteSaveData also drops -backup.msav and the whole SectorInfo, and it cannot be undone.
                //ensureGenerator throws when the map asset is missing, so ask it first: otherwise a sector
                //that can never be regenerated loses its save and reports the failure afterwards.
                ensureGenerator(sector);
                deleteSaveData(sector);
                //vanilla Control#playSector drops the stored spawn when the save is discarded, so a
                //regenerated sector picks a spawn point from the map again instead of reusing one
                sector.info.spawnPosition = 0;
            }
            createSector(sector, origin);
        }

        sector.planet.setLastSector(sector);
        CampaignConfig.data().planet = sector.planet.name;
        CampaignConfig.data().sector = sector.id;
        CampaignConfig.save();

        state.set(State.playing);
    }

    /**
     * Points a sector's launch pads at another sector (or clears the link). This is the server-side
     * replacement for the launch-pad config dialog, which only exists on a client.
     */
    public static void setDestination(Sector sector, @Nullable Sector destination) throws CampaignException{
        //vanilla only allows pad targets on the same planet (LaunchPad#buildConfiguration)
        if(destination != null && destination.planet != sector.planet){
            throw new CampaignException(I18n.get("campaign.destination.other-planet", destination.name(), sector.planet.localizedName));
        }

        sector.info.destination = destination;
        sector.saveInfo();

        sector.info.refreshImportRates(sector.planet);
        if(destination != null){
            destination.info.refreshImportRates(sector.planet);
        }
    }

    /**
     * One-click version of the vanilla landing-pad "redirect exports" button.
     *
     * <p>Vanilla {@code LandingPad#canRedirectExports} requires a base, a different source sector,
     * recorded exports of the pad's configured item, and a destination that is not us yet. The
     * statistics requirement is kept on purpose: without it this would blanket-repoint every sector on
     * the planet and silently undo hand-made routes. When no item is given, any recorded export
     * qualifies, which is the closest server-side equivalent of "this pad's item ships here".</p>
     *
     * @return how many sectors were actually changed
     */
    public static int redirectAllExports(Sector target){
        return redirectAllExports(target, null);
    }

    /**
     * @param item when non-null, only sectors exporting exactly this item are repointed
     *             (vanilla checks {@code SectorInfo#hasExport(item)})
     */
    public static int redirectAllExports(Sector target, @Nullable mindustry.type.Item item){
        int count = 0;

        for(Sector sector : target.planet.sectors){
            if(sector == null || sector == target || !sector.hasBase()) continue;
            if(sector.info.destination == target) continue;
            if(item == null ? !sector.info.anyExports() : !sector.info.hasExport(item)) continue;

            sector.info.destination = target;
            sector.saveInfo();
            count ++;
        }

        target.info.refreshImportRates(target.planet);
        return count;
    }

    /** @return how many sectors already point their exports at {@code target}. */
    public static int countExportsTo(Sector target){
        int count = 0;

        for(Sector sector : target.planet.sectors){
            if(sector == null || sector == target) continue;
            if(sector.info.destination == target) count ++;
        }

        return count;
    }

    /**
     * Wipes a sector back to "never played": deletes its save, clears the stored {@code SectorInfo}
     * and locks its preset again. The sector that is currently loaded is refused, because its world is
     * live.
     *
     * @return true when the sector was reset.
     */
    public static boolean resetSector(@Nullable Sector sector){
        if(sector == null || sector == current() || state.isCampaign() && state.rules.sector == sector){
            return false;
        }

        deleteSaveData(sector);

        sector.save = null;
        sector.info = new mindustry.game.SectorInfo();
        sector.info.hasCore = false;
        sector.info.wasCaptured = false;
        sector.info.destination = null;
        sector.info.origin = null;
        sector.info.items.clear();
        sector.info.production.clear();
        sector.info.rawProduction.clear();
        sector.info.export.clear();
        sector.info.imports.clear();
        sector.saveInfo();

        //other sectors may still point their launch pads at this one; those links would keep feeding a
        //sector that was just wiped, and any export statistic counted it
        for(Sector other : sector.planet.sectors){
            if(other == null || other == sector || other.info == null) continue;
            if(other.info.destination != sector) continue;

            other.info.destination = null;
            other.info.refreshImportRates(sector.planet);
            other.saveInfo();
        }

        if(sector.preset != null){
            sector.preset.clearUnlock();
        }

        return true;
    }

    /**
     * Sets the "already captured" flag of a sector. A captured sector cannot be played normally
     * (waves are off) and, more importantly for a persistent server, its save may still carry
     * {@code rules.disableWorldProcessors}.
     */
    public static void setCaptured(Sector sector, boolean captured){
        sector.info.wasCaptured = captured;

        if(!captured && sector == current()){
            //make the sector playable again: a capture turns waves off and can leave the
            //world-processor gate closed in the saved rules
            state.rules.waves = sector.planet.allowWaves;
            state.rules.disableWorldProcessors = false;
        }

        sector.saveInfo();
    }

    /** Generates a brand new sector and starts playing it. */
    private static void createSector(Sector sector, @Nullable Sector origin) throws CampaignException{
        createSector(sector, origin, null);
    }

    /** @param beforePlay runs after the map is loaded and before {@code logic.play()}, like vanilla. */
    private static void createSector(Sector sector, @Nullable Sector origin, @Nullable Runnable beforePlay) throws CampaignException{
        SectorPreset preset = sector.preset;
        if(preset != null){
            try{
                preset.quietUnlock();
            }catch(Throwable ignored){
                //unlocking the preset is only cosmetic
            }
        }

        ensureGenerator(sector);

        WorldParams params = new WorldParams();
        //re-place the core where the old base was, like vanilla does when a sector is retried
        if(sector.info.spawnPosition != 0){
            params.corePositionOverride = sector.info.spawnPosition;
        }

        boolean retried = false;
        while(true){
            try{
                world.loadSector(sector, params);
                break;
            }catch(IllegalArgumentException e){
                //a campaign map may ship without a core: FileMapGenerator only counts a core that sits
                //on a centre tile of the default team, and Ground Zero's preset forbids a launch loadout,
                //so neither branch ever places one and the generator aborts. Its throw happens *after*
                //the map was loaded, so world.tiles still holds it - read the spawn marker and retry
                //with an explicit core position, which is the one path that places a core regardless.
                if(retried || params.corePositionOverride != 0){
                    logic.reset();
                    throw new CampaignException(I18n.get("campaign.error.generate-failed", sector.name(), Strings.getSimpleMessage(e)), e);
                }
                //the map is gone again by now (loadGenerator discarded it), so the position has to come
                //from the sector size alone: the centre of the map is where campaign maps keep their base
                int size = sector.getSize();
                int pos = arc.math.geom.Point2.pack(size / 2, size / 2);
                Log.info("[CampaignServer] " + I18n.get("campaign.core.no-core-retry", sector.name(), size / 2, size / 2));
                params.corePositionOverride = pos;
                retried = true;
            }catch(Throwable t){
                logic.reset();
                throw new CampaignException(I18n.get("campaign.error.generate-failed", sector.name(), Strings.getSimpleMessage(t)), t);
            }
        }

        state.rules.sector = sector;
        //the world-load hook fires before this assignment on the generation path, so the campaign
        //rules are applied here as well: otherwise a sector keeps the reactor setting carried by its
        //save and the server-wide value only reaches sectors that happen to load later
        applyCampaignRules(sector.planet);
        //vanilla Control#playNewSector: a sector you launch into exports its production back to the
        //origin. Entering a sector without a launch (vote, console) must not touch the pair at all -
        //overwriting it with null silently dropped the export destination the players had configured,
        //so their pads discarded every payload.
        boolean link = CampaignConfig.data().launchPadLinking && origin != null
            && origin != sector && origin.planet == sector.planet;
        if(link){
            sector.info.origin = origin;
            sector.info.destination = origin;
        }else if(origin != null && origin != sector){
            //remember where the operator came from, but keep the configured export target
            sector.info.origin = origin;
        }
        sector.info.attempts ++;

        //vanilla runs beforePlay after loadSector and before logic.play(), so the restored buildings are
        //registered by the time the world starts
        if(beforePlay != null) beforePlay.run();

        //a campaign map whose core sits off-centre makes vanilla's generator bail out with
        //"All maps must have a core"; put one down before anything else touches the world
        ensureCoreExists(sector);

        //vanilla's generator refuses to produce a core-less map ("All maps must have a core"). Continuing
        //instead wrote one to disk, and every later entry had to repair it again before it could be played.
        if(state.rules.defaultTeam.core() == null){
            logic.reset();
            throw new CampaignException(I18n.get("campaign.error.no-core", sector.name()));
        }

        //the launch loadout is placed before the world runs, exactly where vanilla generation puts it
        //(FileMapGenerator#placeLaunchLoadout). Placing it afterwards left logic blocks, item links and
        //power graphs uninitialised, which is what broke an entire map.
        if(origin != null) applyCoreBlueprint(sector, origin);

        //vanilla Control#playNewSector fires this right before logic.play(). Only the load path used to
        //send it, so a generated sector kept whatever rules the map carried (CampaignHooks#applyLogicRules
        //re-enables world processors from here).
        Events.fire(new RulesLoadEvent(state.rules));

        logic.play();

        //anything the loadout added needs its neighbours and power links rebuilt now that the world runs
        if(origin != null) refreshPlacedBuildings();

        saveSector(sector);
        Events.fire(new SectorLaunchEvent(sector));
        //also part of vanilla Control#playNewSector; scripts and mods hook this to run per new game
        Events.fire(Trigger.newGame);

        Log.info("[CampaignServer] " + I18n.get("campaign.log.sector-started", sector.name(), sector.id));
    }

    /** @return how many buildings were rewired. */
    public static int refreshBuildings(){
        return refreshPlacedBuildings();
    }

    /**
     * Rebuilds the neighbour caches of the team's buildings after a loadout placement.
     *
     * <p>Only {@code updateProximity()} is safe here. {@code PowerNode#links} is *player data* - the
     * actual wires - not a cache: clearing it disconnects every node in the sector, and reassigning
     * {@code power.graph} without re-adding the node leaves it in a graph that no longer contains it.
     * Mindustry rebuilds graphs from the links itself once the world runs.</p>
     */
    private static int refreshPlacedBuildings(){
        try{
            int touched = 0;
            for(mindustry.gen.Building build : state.rules.defaultTeam.data().buildings){
                if(build == null || build.tile == null) continue;

                build.updateProximity();
                touched ++;
            }

            if(touched > 0){
                Log.info("[CampaignServer] " + I18n.get("campaign.log.buildings-refreshed", touched));
            }
            return touched;
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.buildings-refresh-failed", Strings.getSimpleMessage(t)));
            return 0;
        }
    }

    /**
     * Places the uploaded core blueprint instead of the plain generated core.
     *
     * <p>{@code Schematics#placeLoadout} is the vanilla routine the launch dialog's choice ends up in:
     * it anchors the schematic's own core tile at the given position, clears whatever is in the way and
     * registers the new core. The spawn position is updated so the player lands on the new core.</p>
     */
    private static void applyCoreBlueprint(Sector sector, @Nullable Sector origin){
        //vanilla only offers a schematic loadout where the planet allows it; Erekir does not, so its
        //sectors always start from the planet's default core and cargo must not be applied either
        if(!sector.allowLaunchSchematics()){
            Log.info("[CampaignServer] " + I18n.get("campaign.core.planet-disallows", sector.planet.localizedName));
            return;
        }

        try{
            mindustry.gen.Building coreBuild = state.rules.defaultTeam.core();
            CoreBlueprints.Entry entry = CoreBlueprints.selectedEntry();
            mindustry.game.Schematic schematic = entry == null ? null : entry.schematic;

            if(schematic != null){
                if(coreBuild == null || coreBuild.tile == null) return;

                int x = coreBuild.tile.x, y = coreBuild.tile.y;
                mindustry.game.Schematics.placeLoadout(schematic, x, y, state.rules.defaultTeam, true);

                sector.info.spawnPosition = arc.math.geom.Point2.pack(x, y);
                Log.info("[CampaignServer] " + I18n.get("campaign.core.applied", sector.name(), schematic.width, schematic.height));
                applyCargo(origin);
                return;
            }

            //no blueprint: honour the chosen single core block when it is an upgrade
            mindustry.world.blocks.storage.CoreBlock chosen = CoreBlueprints.selectedCore();
            if(chosen == null || coreBuild == null || coreBuild.tile == null) return;
            if(coreBuild.block == chosen) return;
            if(!chosen.unlocked()) return;

            int x = coreBuild.tile.x, y = coreBuild.tile.y;
            coreBuild.tile.setBlock(chosen, state.rules.defaultTeam);
            if(coreBuild.tile.build instanceof mindustry.world.blocks.storage.CoreBlock.CoreBuild cb){
                state.teams.registerCore(cb);
            }

            sector.info.spawnPosition = arc.math.geom.Point2.pack(x, y);
            Log.info("[CampaignServer] " + I18n.get("campaign.core.applied-core", sector.name(), chosen.localizedName));
            applyCargo(origin);
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.core.apply-failed", Strings.getSimpleMessage(t)));
        }
    }
    /**
     * @return the packed position of the spawn marker left behind by a map that failed to generate,
     *         or 0 when the loaded world has none.
     *
     * <p>Only meaningful right after {@code world.loadSector} threw: the map has already been loaded
     * but the generator aborted before it could place a core.</p>
     */
    private static int spawnPositionFromLoadedMap(){
        try{
            for(mindustry.world.Tile tile : world.tiles){
                if(tile != null && tile.overlay() == mindustry.content.Blocks.spawn){
                    return tile.pos();
                }
            }

            //no marker: fall back to the middle of the map, shrinking inwards until a tile is usable
            int cx = world.width() / 2, cy = world.height() / 2;
            mindustry.world.Tile middle = world.tile(cx, cy);
            return middle == null ? 0 : middle.pos();
        }catch(Throwable ignored){
            return 0;
        }
    }

    /**
     * Places a core when the generated world has none.
     *
     * <p>{@code FileMapGenerator} only counts a core it finds as {@code tile.isCenter() &&
     * tile.block() instanceof CoreBlock && team matches}; a campaign map whose core sits off-centre (or
     * whose centre tile was claimed by something else) makes that loop end with {@code anyCores == false}
     * and the generator throws "All maps must have a core". Ground Zero is such a map here, so a sector
     * that cannot be generated would strand the whole campaign.</p>
     *
     * <p>The core goes on the stored spawn position when one exists, otherwise on the tile the map
     * marked as the spawn, otherwise in the middle. Vanilla only needs <em>a</em> core, and the launch
     * dialog re-places the loadout around whatever exists afterwards.</p>
     *
     * @return true when a core was placed
     */
    private static boolean ensureCoreExists(Sector sector){
        if(state.rules.defaultTeam.core() != null) return false;

        mindustry.world.blocks.storage.CoreBlock core =
            sector.planet.defaultCore instanceof mindustry.world.blocks.storage.CoreBlock cb ? cb : null;
        if(core == null) return false;

        int wx = -1, wy = -1;

        //1. the sector's stored spawn
        if(sector.info != null && sector.info.spawnPosition != 0){
            wx = arc.math.geom.Point2.x(sector.info.spawnPosition);
            wy = arc.math.geom.Point2.y(sector.info.spawnPosition);
        }

        //2. the map's own spawn overlay
        if(wx < 0 || wy < 0){
            for(mindustry.world.Tile tile : world.tiles){
                if(tile != null && tile.overlay() == mindustry.content.Blocks.spawn){
                    wx = tile.x;
                    wy = tile.y;
                    break;
                }
            }
        }

        //3. the middle of the map
        if(wx < 0 || wy < 0){
            wx = world.width() / 2;
            wy = world.height() / 2;
        }

        //walk outwards a little: the middle may be occupied by terrain or another block
        for(int radius = 0; radius <= 16; radius++){
            for(int dx = -radius; dx <= radius; dx++){
                for(int dy = -radius; dy <= radius; dy++){
                    if(Math.max(Math.abs(dx), Math.abs(dy)) != radius) continue;
                    mindustry.world.Tile tile = world.tile(wx + dx, wy + dy);
                    if(tile == null || !tile.block().isAir() || tile.solid()) continue;

                    tile.setBlock(core, state.rules.defaultTeam);
                    if(tile.build instanceof mindustry.world.blocks.storage.CoreBlock.CoreBuild build){
                        state.teams.registerCore(build);
                    }
                    if(sector.info != null){
                        sector.info.spawnPosition = arc.math.geom.Point2.pack(tile.x, tile.y);
                    }
                    Log.info("[CampaignServer] " + I18n.get("campaign.core.placed-fallback",
                        sector.name(), tile.x, tile.y, core.localizedName));
                    return true;
                }
            }
        }

        Log.err("[CampaignServer] " + I18n.get("campaign.core.place-failed", sector.name()));
        return false;
    }

    /** Adds the configured launch cargo to the core that was just placed. */
    private static void applyCargo(@Nullable Sector origin){
        try{
            mindustry.gen.Building core = state.rules.defaultTeam.core();
            if(core == null) return;

            //the blueprint's blocks are paid for first, exactly like vanilla's PlanetDialog#launch
            Seq<mindustry.type.ItemStack> charged = LaunchCargo.chargeBlueprint(origin);
            if(!charged.isEmpty()){
                StringBuilder cost = new StringBuilder();
                for(mindustry.type.ItemStack stack : charged){
                    if(cost.length() > 0) cost.append(", ");
                    cost.append(stack.item.localizedName).append(" x").append(stack.amount);
                }
                Log.info("[CampaignServer] " + I18n.get("campaign.core.blueprint-charged", cost.toString()));
            }

            int capacity = core.block instanceof mindustry.world.blocks.storage.CoreBlock cb ? cb.itemCapacity : 0;
            LaunchCargo.apply(core.items, capacity, origin);
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.cargo.apply-failed", Strings.getSimpleMessage(t)));
        }
    }

    private static boolean loadSectorSave(Sector sector){        SaveSlot slot = sector.save;
        if(slot == null || slot.file == null || !slot.file.exists()){
            return false;
        }

        if(!SaveIO.isSaveValid(slot.file)){
            Log.warn("[CampaignServer] " + I18n.get("campaign.log.sector-save-corrupt", slot.file.name()));
            return false;
        }

        try{
            SaveIO.load(slot.file, world.makeSectorContext(sector));
            state.rules.sector = sector;
            state.rules.cloudColor = sector.planet.landCloudColor;
            state.set(State.playing);

            slot.meta = SaveIO.getMeta(slot.file);
            Events.fire(new RulesLoadEvent(state.rules, true));

            Log.info("[CampaignServer] " + I18n.get("campaign.log.sector-loaded", sector.name(), sector.id, slot.file.name()));
            return true;
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.sector-load-failed", slot.file.name()), t);
            logic.reset();
            return false;
        }
    }

    /** Stops hosting and clears the world. */
    public static void stopHosting(){
        saveCurrent();

        logic.reset();

        if(net.active()){
            net.closeServer();
        }
        state.set(State.menu);
    }

    // ---------------------------------------------------------------- saving

    /** @return whether the playing sector was saved successfully. */
    public static boolean saveCurrent(){
        Sector sector = current();
        return sector != null && saveSector(sector);
    }

    /** Writes the sector to its save file and flushes its {@code SectorInfo}. */
    public static boolean saveSector(@Nullable Sector sector){
        if(sector == null || net.client() || state.isMenu()){
            return false;
        }
        //only the active sector can be serialized: SaveIO writes the current world
        if(sector != current()){
            Log.warn("[CampaignServer] " + I18n.get("campaign.log.sector-not-active", sector.name()));
            return false;
        }

        try{
            Fi file = sectorFile(sector);
            SaveIO.save(file);

            if(sector.save == null || sector.save.file == null || !sector.save.file.equals(file)){
                sector.save = createSlot(file, null);
            }else{
                sector.save.meta = SaveIO.getMeta(file);
            }

            sector.saveInfo();
            return true;
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.sector-save-failed", sector.name()), t);
            return false;
        }
    }

    /**
     * Copies the live core's items into {@code SectorInfo} and persists it, the way
     * {@code SectorInfo#prepare} does on save.
     */
    private static void refreshSectorInfo(@Nullable Sector sector){
        if(sector == null || sector.info == null || sector != current() || state.isMenu()) return;
        try{
            sector.info.prepare(sector);
            sector.saveInfo();
        }catch(Throwable ignored){
            //a stale snapshot must never abort a launch
        }
    }

    /** @return the save file used for a sector, matching vanilla's naming scheme. */
    public static Fi sectorFile(Sector sector){
        return saveDirectory.child("sector-" + sector.planet.name + "-" + sector.id + "." + saveExtension);
    }

    /** Deletes a sector's save file and its {@code SectorInfo}. */
    public static void deleteSaveData(@Nullable Sector sector){
        if(sector == null) return;

        Fi file = sectorFile(sector);
        deleteFile(file);
        deleteFile(SaveIO.backupFileFor(file));

        sector.save = null;
        sector.clearInfo();
    }

    /** Looks for existing {@code sector-*.msav} files and re-attaches them to their sectors. */
    public static void scanSaves(){
        if(saveDirectory == null || !saveDirectory.exists()) return;

        int found = 0;
        for(Fi file : saveDirectory.list()){
            if(!file.name().startsWith("sector-") || !file.extEquals(saveExtension)) continue;
            //backups share the sector- prefix but must not be picked as the primary slot
            //backups, lost copies and the preserve copies share the prefix but are not the slot
            if(file.name().contains("backup") || file.name().contains(".lost-")) continue;

            try{
                SaveMeta meta = SaveIO.getMeta(file);
                if(meta == null || meta.rules == null || meta.rules.sector == null) continue;

                Sector sector = meta.rules.sector;
                if(sector.save == null){
                    sector.save = createSlot(file, meta);
                }
                found ++;
            }catch(Throwable t){
                Log.warn("[CampaignServer] " + I18n.get("campaign.log.sector-save-unreadable", file.name(), Strings.getSimpleMessage(t)));
            }
        }

        if(found > 0){
            Log.info("[CampaignServer] " + I18n.get("campaign.log.sector-saves-found", found));
        }
    }

    private static @Nullable SaveSlot createSlot(Fi file, @Nullable SaveMeta meta){
        if(saves == null) return null;

        try{
            SaveSlot slot = saves.new SaveSlot(file);
            slot.meta = meta != null ? meta : SaveIO.getMeta(file);
            slot.setName(file.nameWithoutExtension());
            slot.setAutosave(true);
            return slot;
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.slot-failed", file.name()), t);
            return null;
        }
    }

    private static void deleteFile(@Nullable Fi file){
        try{
            if(file != null && file.exists()){
                file.delete();
            }
        }catch(Throwable t){
            Log.warn("[CampaignServer] " + I18n.get("campaign.log.delete-failed", file == null ? "null" : file.path()));
        }
    }

    // ---------------------------------------------------------------- client sync

    /** Sends the current world to every connected player. */
    public static void resyncAll(){
        for(Player player : Groups.player.copy()){
            resync(player);
        }
    }

    /** Sends the current world to one player. */
    public static void resync(@Nullable Player player){
        if(player == null || player.con == null || !player.isAdded()) return;

        try{
            Call.worldDataBegin(player.con);
            netServer.sendWorldData(player);
        }catch(Throwable t){
            Log.err("[CampaignServer] " + I18n.get("campaign.log.resync-failed", player.plainName()), t);
        }
    }

    // ---------------------------------------------------------------- sector map assets

    /**
     * Sector presets ship their maps inside Mindustry's assets, which a bare
     * {@code server-release.jar} does not contain. If the map is missing, try to load an
     * equivalent {@code .msav} from the server's map folder or the plugin data folder.
     */
    private static void ensureGenerator(Sector sector) throws CampaignException{
        SectorPreset preset = sector.preset;
        if(preset == null || preset.generator == null) return;
        if(preset.generator.map != null) return;

        Map map = findExternalMap(preset);
        if(map != null){
            preset.generator = new FileMapGenerator(map, preset);
            Log.info("[CampaignServer] " + I18n.get("campaign.log.external-map", map.file.name(), preset.name));
            return;
        }

        throw new CampaignException(assetHint(preset));
    }

    private static @Nullable Map findExternalMap(SectorPreset preset){
        Seq<Fi> candidates = new Seq<>();
        candidates.add(customMapDirectory.child(preset.name + "." + saveExtension));
        candidates.add(customMapDirectory.child(preset.planet.name + "/" + preset.name + "." + saveExtension));

        Fi pluginData = CampaignConfig.dataFolder();
        if(pluginData != null){
            candidates.add(pluginData.child("maps/" + preset.name + "." + saveExtension));
            candidates.add(pluginData.child("maps/" + preset.planet.name + "/" + preset.name + "." + saveExtension));
        }

        for(Fi file : candidates){
            if(file == null || !file.exists()) continue;
            try{
                return MapIO.createMap(file, true);
            }catch(Throwable t){
                Log.warn("[CampaignServer] " + I18n.get("campaign.log.map-read-failed", file.path(), Strings.getSimpleMessage(t)));
            }
        }

        return maps.byName(preset.name);
    }

    private static String assetHint(SectorPreset preset){
        return I18n.get("campaign.error.map-missing", preset.name, preset.planet.name);
    }
}
