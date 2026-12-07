// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 colorgarden <colorgarden@outlook.com>

package top.colorgarden.config;

import top.colorgarden.CampaignServerMod;
import top.colorgarden.util.I18n;




import arc.files.Fi;
import arc.util.Log;
import arc.util.Nullable;
import arc.util.Strings;
import arc.util.serialization.Json;
import arc.util.serialization.JsonWriter;
import mindustry.io.JsonIO;

import static mindustry.Vars.dataDirectory;

/**
 * Persistent plugin configuration, stored as {@code <server>/config/mods/campaign-server-side/config.json}.
 * Missing or corrupt files fall back to the defaults.
 */
public class CampaignConfig{
    private static CampaignConfig data = new CampaignConfig();
    private static @Nullable Fi file;

    /** Writes every field (unlike {@link JsonIO}, which omits values that equal the defaults). */
    private static final Json writer = new Json();
    static{
        writer.setUsePrototypes(false);
        writer.setOutputType(JsonWriter.OutputType.json);
    }

    // --- campaign ---

    /** Internal name of the planet used by the campaign, e.g. "serpulo" or "erekir". */
    public String planet = "serpulo";
    /** Sector id that was played last. -1 means "use the planet's last/start sector". */
    public int sector = -1;
    /** Message language: "auto" (JVM locale), "en" or a bundle locale such as "zh_CN". */
    public String language = "auto";
    /** Automatically resume the last sector when the server starts. */
    public boolean autoStart = false;

    // --- saving ---

    /** Save the played sector periodically. */
    public boolean autosave = true;
    /** Seconds between autosaves. */
    /** Override for the vanilla autosave interval; 0 follows the game setting ("saveinterval"). */
    public float autosaveSeconds = 0f;
    /** Save the played sector when the server shuts down. */
    public boolean saveOnExit = true;
    /** True when the game was paused on purpose; restored after a restart. */
    public boolean paused = false;
    /** Vanilla does not do this: apply the selected core blueprint when a lost sector is rebuilt. */
    public boolean blueprintOnRebuild = true;
    /** Delete the sector save when the sector is lost (matches the client's "clear sector on loss" rule). */
    public boolean clearSectorOnLose = false;
    /** Rebuild a sector whose save has no core left; false keeps the world as it was found. */
    public boolean regenerateLostSector = false;

    // --- permissions ---

    /** Master switch for sector switching (commands and API). */
    public boolean allowSectorSwitch = true;
    /** Master switch for research unlocking (commands and API). */
    public boolean allowResearch = true;
    /** Only admins may switch the sector; when false every player may use /sector. */
    public boolean sectorSwitchAdminOnly = true;
    /** Only sectors that are unlocked in the campaign may be entered (same rules as the vanilla planet view). */
    public boolean enforceSectorUnlock = true;
    /** Server admins may enter locked sectors anyway (console commands always may). */
    public boolean adminBypassLock = true;

    /**
     * Require and consume items for research, like the vanilla campaign: the cost is paid from the
     * storage of every sector with a base on the same planet, current sector last.
     */
    public boolean researchCosts = true;

    /**
     * Strict tech tree. When true (default) research unlocks <b>only</b> the requested content: if one
     * of its parents in the tech tree is still locked the request is refused and the missing parent is
     * named. When false the whole ancestor chain is unlocked along with it.
     */
    public boolean researchStrict = true;

    /** Allow switching planets at all. */
    public boolean allowPlanetSwitch = true;
    /** Only admins may switch planets; when false every player may use /planet. */
    public boolean planetSwitchAdminOnly = true;
    /** Allow "switch planet" votes. Independent of {@link #planetSwitchAdminOnly}. */
    public boolean votePlanet = true;

    /** Only admins may unlock research; when false every player may use /research. */
    public boolean researchAdminOnly = true;

    // --- voting ---

    /** Allow players to start votes at all. */
    public boolean voting = true;
    /** Allow votes that switch the campaign sector. */
    public boolean voteSector = true;
    /** Allow votes that unlock a research entry. */
    public boolean voteResearch = true;
    /** Allow votes that point the current sector's launch pads at another sector (same planet). */
    public boolean voteDestination = true;
    /** Allow votes that redirect the exports of every sector on the planet to the current one. */
    public boolean voteRedirect = true;
    /** Allow votes that pause or resume the simulation. */
    public boolean votePause = true;
    /** Allow votes that abandon the current sector (vanilla surrender). */
    public boolean voteAbandon = true;
    /** Ask the initiating player for the core/cargo before a sector is generated. */
    public boolean promptLaunch = true;
    /** Allow votes that skip the next wave. */
    public boolean voteWave = true;
    /** Seconds to wait before the same player may skip another wave. */
    public float skipWaveCooldown = 30f;

    // --- campaign rules (the same dialog the vanilla campaign offers) ---

    /** Campaign difficulty: casual / easy / normal / hard / eradication. */
    /**
     * Campaign rules are per planet: the fields below are only the <em>seed</em> used the first time a
     * planet is played. After that the planet's own {@code campaignRules} own the values, so Serpulo
     * and Erekir can use different difficulties and rule flags.
     */
    public String difficulty = "normal";
    /** Planets whose rules were already seeded from the values above. */
    public arc.struct.Seq<String> initializedPlanets = new arc.struct.Seq<>();
    /** {@code reactorExplosions} per planet: CampaignRules has no field for it. */
    public arc.struct.ObjectMap<String, Boolean> planetReactorExplosions = new arc.struct.ObjectMap<>();
    /** Enemy sectors invade the ones you own. */
    public boolean ruleSectorInvasion = false;
    /** Fog of war. */
    public boolean ruleFog = false;
    /** Hide enemy spawn points. */
    public boolean ruleHideSpawns = false;
    /** Unpredictable AI waves. */
    public boolean ruleRandomWaveAI = false;
    /** RTS attack AI for the enemy team. */
    public boolean ruleRtsAI = false;
    /** Disallow pausing. */
    public boolean rulePauseDisabled = false;
    /** Vanilla rules#reactorExplosions: reactors explode and damage surrounding blocks. */
    public boolean ruleReactorExplosions = true;
    /** Rebuild the terrain-based weather schedule on every world load. */
    public boolean weatherSystem = true;
    /** Drive the planet day/night cycle and push the ambient light to clients. */
    public boolean dayNightCycle = true;
    /** Seconds between ambient-light broadcasts to clients; 0 disables the push. */
    public float dayNightSyncSeconds = 5f;
    /** Share of online players that must vote yes for a vote to pass (0.1 - 1). */
    public float votePercent = 0.6f;
    /** Minimum online players needed to start a vote. */
    public int voteMinPlayers = 2;

    /** How long a vote stays open, in seconds. */
    public float voteDuration = 15f;
    /**
     * How a vote is decided.
     * <ul>
     *   <li>{@code majority} - decided once everyone online has voted, or on timeout: more yes than no.
     *       This is the default: a minority cannot block the vote.</li>
     *   <li>{@code threshold} - pass at {@code ceil(online * votePercent)} yes votes, fail at the same
     *       number of no votes.</li>
     *   <li>{@code veto} - a single no vote fails the vote immediately; yes still needs the threshold.</li>
     * </ul>
     */
    public String voteDecision = "majority";
    /**
     * How players who never cast a ballot are counted when a vote ends:
     * {@code abstain} (neither side), {@code yes} or {@code no}. The yes quorum is required in all
     * three cases; this only decides the side those silent players land on.
     */
    public String unvoted = "abstain";
    /** Seconds without a new vote before the vote resolves; <= 0 disables the idle timeout. */
    public float voteTimeout = 10f;

    /** Cooldown before the same player can start another vote, in seconds (measured from the result). */
    public float voteCooldown = 2f;
    /** Seconds before the end of the window at which the ballot dialog is pushed. */
    public float votePushSeconds = 5f;
    /** Players who did not move for {@link #afkSeconds} are ignored for vote quorums. */
    public boolean afkEnabled = true;
    /** How long a player may stand still before being treated as AFK, in seconds. */
    public float afkSeconds = 60f;

    // --- misc ---

    /**
     * Keep world (privileged) processors running. Vanilla {@code Logic#sectorCapture} sets
     * {@code rules.disableWorldProcessors = true}, and Rules is stored in the sector save as JSON,
     * so after any capture that sector would never execute logic again - even when it is loaded in a
     * later session. A dedicated campaign server keeps playing those sectors, so the flag is cleared.
     */
    public boolean worldProcessors = true;

    
    /** Send a short notice with the command hints to every player that joins. */
    public boolean joinInfo = true;

    /** Announce newly unlocked research and newly reachable sectors in chat. */
    public boolean announceUnlocks = true;

    /** Announce sector changes to every player. */
    public boolean announce = true;
    /** Link launch pads to the sector a new sector was started from, like a vanilla sector launch does. */
    public boolean launchPadLinking = true;

    /** Re-sync connected clients (send the new world) after a sector change instead of kicking them. */
    public boolean resyncClients = true;

    public static CampaignConfig data(){
        return data;
    }

    public static void load(){
        Fi source = configFile();
        if(source == null) return;

        if(source.exists()){
            try{
                CampaignConfig loaded = JsonIO.read(CampaignConfig.class, source.readString());
                if(loaded != null){
                    data = loaded;
                }
                Log.info("[CampaignServer] " + I18n.get("campaign.log.config-loaded", source.path()));
            }catch(Throwable t){
                Log.warn("[CampaignServer] " + I18n.get("campaign.log.config-broken", source.path(), Strings.getSimpleMessage(t)));
            }
        }else{
            save();
        }

        //NaN compares false against every bound, so a "/ca vote window NaN" used to survive the clamps,
        //make endsAt immediate and then get persisted
        if(!Float.isFinite(data.voteTimeout) || data.voteTimeout < 0f) data.voteTimeout = 0f;
        if(!Float.isFinite(data.voteDuration) || data.voteDuration < 0f) data.voteDuration = 60f;
        if(!Float.isFinite(data.voteCooldown) || data.voteCooldown < 0f) data.voteCooldown = 0f;
        if(!Float.isFinite(data.votePercent) || data.votePercent <= 0f || data.votePercent > 1f){
            data.votePercent = Math.min(1f, Math.max(0.05f, 0.6f));
        }
        if(!Float.isFinite(data.votePushSeconds) || data.votePushSeconds < 0f) data.votePushSeconds = 0f;
        if(!Float.isFinite(data.autosaveSeconds)) data.autosaveSeconds = 300f;
        if(!"veto".equalsIgnoreCase(data.voteDecision) && !"majority".equalsIgnoreCase(data.voteDecision)){
            data.voteDecision = "threshold";
        }else{
            data.voteDecision = data.voteDecision.toLowerCase();
        }
        if(!"yes".equalsIgnoreCase(data.unvoted) && !"no".equalsIgnoreCase(data.unvoted)){
            data.unvoted = "abstain";
        }else{
            data.unvoted = data.unvoted.toLowerCase();
        }

        if(data.autosaveSeconds < 0f){
            data.autosaveSeconds = 0f;
        }
    }

    /**
     * Writes the config file with every option spelled out (so it can be edited without guessing names).
     *
     * <p>The plugin only changes {@code planet}/{@code sector} while it runs; everything else is owned by the
     * file. Those two values are therefore merged into whatever is on disk, so a config edited while the
     * server is running is never clobbered by a sector switch or a shutdown.</p>
     */
    public static void save(){
        Fi target = configFile();
        if(target == null) return;

        try{
            target.parent().mkdirs();

            //the plugin owns only planet/sector; everything else belongs to the file. Read it back and
            //keep its values, otherwise an option edited while the server runs was silently reverted on
            //the next sector switch (this method's own contract, previously not implemented).
            CampaignConfig merged = null;
            if(target.exists()){
                try{
                    merged = JsonIO.read(CampaignConfig.class, target.readString());
                }catch(Throwable ignored){
                    //a broken file is replaced by the in-memory settings instead of being merged
                    merged = null;
                }
            }

            if(merged != null){
                merged.planet = data.planet;
                merged.sector = data.sector;
            }

            CampaignConfig out = merged != null ? merged : data;

            //write aside and move into place: writeString truncates in place, so a shutdown in the middle
            //of the write left a half-written file that then loaded as defaults
            Fi temp = target.parent().child(target.name() + ".tmp");
            temp.writeString(writer.prettyPrint(out));
            if(target.exists()){
                target.copyTo(target.parent().child(target.name() + ".bak"));
            }
            temp.moveTo(target);
        }catch(Throwable t){
            Log.warn("[CampaignServer] " + I18n.get("campaign.log.config-write-failed", target.path()));
        }
    }

    /** Folder for plugin data (extra sector maps, exports). Never null once the game is initialized. */
    public static @Nullable Fi dataFolder(){
        Fi target = configFile();
        if(target == null) return null;
        Fi folder = target.parent().child("data");
        folder.mkdirs();
        return folder;
    }

    /** @return the config file location, or null before the game is initialized. */
    public static @Nullable Fi location(){
        return configFile();
    }

    private static @Nullable Fi configFile(){
        if(file != null) return file;

        try{
            CampaignServerMod mod = CampaignServerMod.instance;
            if(mod != null){
                file = mod.getConfig();
                return file;
            }
        }catch(Throwable ignored){
            //mod is not registered - fall through to a stable data directory path
        }

        if(dataDirectory == null) return null;

        Fi folder = dataDirectory.child("campaign-server");
        folder.mkdirs();
        file = folder.child("config.json");
        return file;
    }
}
