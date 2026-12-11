// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 colorgarden <colorgarden@outlook.com>

package top.colorgarden.command;

import top.colorgarden.config.CampaignConfig;
import top.colorgarden.core.ActivityTracker;
import top.colorgarden.core.ResearchService;
import top.colorgarden.core.SectorService;
import top.colorgarden.util.I18n;

import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Nullable;
import mindustry.core.GameState;
import mindustry.ctype.UnlockableContent;
import mindustry.gen.Call;
import mindustry.gen.Player;
import mindustry.type.Planet;
import mindustry.type.Sector;
import mindustry.ui.Menus;

/**
 * Admin panel: the same operations the console offers, as native dialogs.
 *
 * <p>Research, sector/planet switching, launch pad wiring, pause, difficulty, campaign rules and the
 * vote settings are all reachable from here without typing commands. Everything is admin only; the
 * menu is only pushed after an admin check.</p>
 */
public class AdminPanel{
    /** Research is laid out two per row, so a page holds six rows; other lists use one per row. */
    private static final int perPage = 12;

    //declared once; PanelManager hands out the ids on first use, so nothing depends on init order
    private static final top.colorgarden.ui.PanelManager.Panel main =
        top.colorgarden.ui.PanelManager.menu("admin.main", AdminPanel::onMain);
    private static final top.colorgarden.ui.PanelManager.Panel list =
        top.colorgarden.ui.PanelManager.menu("admin.list", AdminPanel::onList);
    private static final top.colorgarden.ui.PanelManager.Panel settings =
        top.colorgarden.ui.PanelManager.menu("admin.settings", AdminPanel::onSettings);
    private static final top.colorgarden.ui.PanelManager.Panel difficulty =
        top.colorgarden.ui.PanelManager.menu("admin.difficulty", AdminPanel::onDifficulty);
    private static final top.colorgarden.ui.PanelManager.Panel rules =
        top.colorgarden.ui.PanelManager.menu("admin.rules", AdminPanel::onRules);
    private static final top.colorgarden.ui.PanelManager.Panel search =
        top.colorgarden.ui.PanelManager.input("admin.search", AdminPanel::onSearch);
    private static final top.colorgarden.ui.PanelManager.Panel coreInput =
        top.colorgarden.ui.PanelManager.input("admin.core-input", AdminPanel::onCoreInput);
    private static final top.colorgarden.ui.PanelManager.Panel coreType =
        top.colorgarden.ui.PanelManager.menu("admin.core-type", AdminPanel::onCoreType);
    private static final top.colorgarden.ui.PanelManager.Panel abandon =
        top.colorgarden.ui.PanelManager.menu("admin.abandon", AdminPanel::onAbandon);
    private static final top.colorgarden.ui.PanelManager.Panel skip =
        top.colorgarden.ui.PanelManager.menu("admin.skip", AdminPanel::onSkip);
    private static final top.colorgarden.ui.PanelManager.Panel skipInput =
        top.colorgarden.ui.PanelManager.input("admin.skip-input", AdminPanel::onSkipInput);

    private enum Purpose{ research, sector, planet, pad }

    private static class ListState{
        Purpose purpose;
        int page;
        /** True when locked/unavailable entries are listed as well. */
        boolean showAll;
        Seq<top.colorgarden.vote.CampaignVote.Choice> entries = new Seq<>();
    }

    private static final ObjectMap<Player, ListState> states = new ObjectMap<>();

    // ---------------------------------------------------------------- main

    public static void openMain(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        String message = I18n.get("campaign.admin.message",
            I18n.get("campaign.decision." + CampaignConfig.data().voteDecision), (int)CampaignConfig.data().voteDuration,
            ActivityTracker.activeCount(), mindustry.gen.Groups.player.size());

        //the same table the vote panel uses; the operator layout differs only in which actions it lists
        top.colorgarden.ui.PanelManager.show(player, main, I18n.get("campaign.admin.title"), message, top.colorgarden.ui.CampaignActions.admin().labels());
    }

    private static void onMain(Player player, int option){
        if(option < 0) return;
        if(!player.admin) return;
        Log.info("[CampaignServer] admin menu option @ picked by @", option, player.name);

        top.colorgarden.ui.CampaignActions.Do action = top.colorgarden.ui.CampaignActions.admin().at(option);
        if(action == null || action == top.colorgarden.ui.CampaignActions.Do.close){
            top.colorgarden.ui.PanelManager.hide(player, main);
            return;
        }

        switch(action){
            //research and sector switching behave the same here: both open a pickable list, the only
            //difference in the vote menu is that the vote asks the others first
            case research -> showList(player, Purpose.research, 0);
            case sector -> showList(player, Purpose.sector, 0);
            case planet -> showList(player, Purpose.planet, 0);
            case destination -> showList(player, Purpose.pad, 0);
            case redirect -> {
                //one click: every sector that exports something now points at this one
                var current = top.colorgarden.core.SectorService.current();
                if(current == null){
                    player.sendMessage(I18n.get("campaign.msg.not-playing"));
                    return;
                }
                int changed = top.colorgarden.core.SectorService.redirectAllExports(current);
                int total = top.colorgarden.core.SectorService.countExportsTo(current);
                //an operator action: answer the operator, not the whole server
                player.sendMessage(changed == 0
                    ? I18n.get("campaign.vote.redirect-none", total, current.name())
                    : I18n.get("campaign.vote.redirect-done", changed, current.name(), total));
                top.colorgarden.ui.PanelManager.hide(player, main);
            }
            case pause -> {
                boolean pause = !mindustry.Vars.state.isPaused();
                mindustry.Vars.state.set(pause ? GameState.State.paused : GameState.State.playing);
                player.sendMessage(I18n.get(pause ? "campaign.sim.paused" : "campaign.sim.resumed"));
            }
            case skip -> openSkip(player);
            case settings -> openSettings(player);
            case difficulty -> openDifficulty(player);
            case rules -> openRules(player);
            case abandon -> askAbandon(player);
            default -> top.colorgarden.ui.PanelManager.hide(player, main);
        }
    }

    /** Text input for the base64 core blueprint. */
    private static void onCoreInput(Player player, String text){
        if(player == null || !player.admin) return;

        String problem = top.colorgarden.core.CoreBlueprints.check(text);
        if(problem != null){
            player.sendMessage("[scarlet]" + problem);
            return;
        }

        top.colorgarden.core.CoreBlueprints.add(text);
        player.sendMessage(I18n.get("campaign.core.saved-message", top.colorgarden.core.CoreBlueprints.describe()));
    }

    // ---------------------------------------------------------------- lists

    private static void showList(Player player, Purpose purpose, int page){
        showList(player, purpose, page, false);
    }

    private static void showList(Player player, Purpose purpose, int page, boolean showAll){
        showEntries(player, purpose, entries(purpose, showAll), page, showAll);
    }

    private static void showEntries(Player player, Purpose purpose, Seq<top.colorgarden.vote.CampaignVote.Choice> entries, int page, boolean showAll){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        top.colorgarden.ui.PanelManager.hide(player, main);

        int pages = Math.max(1, (entries.size + perPage - 1) / perPage);
        int current = Math.max(0, Math.min(page, pages - 1));

        ListState state = new ListState();
        state.purpose = purpose;
        state.page = current;
        state.showAll = showAll;
        state.entries = entries;
        states.put(player, state);

        int start = current * perPage;
        int end = Math.min(entries.size, start + perPage);

        Seq<String[]> rows = new Seq<>();

        if(entries.isEmpty()){
            rows.add(new String[]{I18n.get("campaign.admin.empty")});
        }else if(purpose == Purpose.research){
            //research can be long, so it is laid out two per row like the vote list
            for(int i = start; i < end; i += 2){
                String left = entries.get(i).label;
                String right = i + 1 < end ? entries.get(i + 1).label : "";
                rows.add(right.isEmpty() ? new String[]{left} : new String[]{left, right});
            }
        }else{
            for(int i = start; i < end; i++){
                rows.add(new String[]{entries.get(i).label});
            }
        }

        //the same filters the vote list offers; without them a locked target could never be reached
        if(purpose == Purpose.research || purpose == Purpose.sector){
            rows.add(new String[]{I18n.get(showAll ? "campaign.menu.show-ready" : "campaign.menu.show-all")});
        }

        rows.add(new String[]{I18n.get("campaign.menu.prev"), I18n.get("campaign.menu.next")});
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, list, I18n.get("campaign.admin.title"),
            I18n.get("campaign.menu.list-message", current + 1, pages, I18n.get("campaign.admin." + purpose.name())),
            rows.toArray(String[].class));
    }

    private static Seq<top.colorgarden.vote.CampaignVote.Choice> entries(Purpose purpose, boolean showAll){
        Seq<top.colorgarden.vote.CampaignVote.Choice> out = new Seq<>();

        switch(purpose){
            //research and sector use exactly the same source as the vote lists, so the only
            //difference between the two menus is whether the others have to agree first
            case research -> out.addAll(top.colorgarden.vote.CampaignVote.search(
                top.colorgarden.vote.CampaignVote.Kind.research, "", 200, showAll));
            case sector -> out.addAll(top.colorgarden.vote.CampaignVote.search(
                top.colorgarden.vote.CampaignVote.Kind.sector, "", 200, showAll, false));
            case planet -> {
                for(Planet planet : SectorService.planets()){
                    if(planet == SectorService.planet()) continue;
                    if(SectorService.targetFor(planet) == null) continue;
                    out.add(new top.colorgarden.vote.CampaignVote.Choice(
                        planet.localizedName + " (" + planet.name + ")", planet.name));
                }
            }
            case pad -> {
                Sector current = SectorService.current();
                if(current == null) return out;

                for(Sector sector : current.planet.sectors){
                    if(sector == null || sector == current || !sector.hasBase()) continue;
                    out.add(new top.colorgarden.vote.CampaignVote.Choice(
                        sector.name() + " (" + current.planet.name + ":" + sector.id + ")",
                        current.planet.name + ":" + sector.id));
                }
            }
        }

        return out;
    }

    private static void onList(Player player, int option){
        if(option < 0) return;

        ListState state = states.get(player);
        if(state == null || !player.admin) return;

        int start = state.page * perPage;
        int shown = Math.min(state.entries.size, start + perPage) - start;
        int note = state.entries.isEmpty() ? 1 : 0;
        int filter = state.purpose == Purpose.research || state.purpose == Purpose.sector ? 1 : 0;

        if(option < shown){
            act(player, state.purpose, state.entries.get(start + option).target);
            return;
        }

        //the "nothing to pick" note is a dead cell; clicking it redraws the page
        if(note > 0 && option == shown){
            showList(player, state.purpose, state.page, state.showAll);
            return;
        }

        int cursor = shown + note;

        if(filter > 0 && option == cursor){
            showList(player, state.purpose, 0, !state.showAll);
        }else if(option == cursor + filter){
            showList(player, state.purpose, state.page - 1, state.showAll);
        }else if(option == cursor + filter + 1){
            showList(player, state.purpose, state.page + 1, state.showAll);
        }else if(option == cursor + filter + 2){
            top.colorgarden.ui.PanelManager.hide(player, list);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, list);
        }
    }

    private static void act(Player player, Purpose purpose, String id){
        try{
            switch(purpose){
                case research -> {
                    UnlockableContent content = ResearchService.find(id);
                    if(content == null){
                        player.sendMessage(I18n.get("campaign.research.unknown", id));
                        return;
                    }
                    boolean changed = ResearchService.research(content, false);
                    player.sendMessage(I18n.get(changed
                        ? "campaign.client.research.ok" : "campaign.client.research.already", I18n.content(content)));
                }
                case sector -> {
                    Sector sector = SectorService.resolve(id);
                    if(sector == null){
                        player.sendMessage(I18n.get("campaign.error.no-such-sector", id));
                        return;
                    }
                    SectorService.enter(sector, false, true);
                }
                case planet -> {
                    Planet planet = SectorService.planetByName(id);
                    Sector target = planet == null ? null : SectorService.targetFor(planet);
                    if(target == null){
                        player.sendMessage(I18n.get("campaign.planet.empty", id));
                        return;
                    }
                    SectorService.enter(target, false, true);
                }
                case pad -> {
                    Sector current = SectorService.current();
                    Sector destination = SectorService.resolve(id);
                    if(current == null || destination == null){
                        player.sendMessage(I18n.get("campaign.error.no-such-sector", id));
                        return;
                    }
                    SectorService.setDestination(current, destination);
                    player.sendMessage(I18n.get("campaign.destination.set", current.name(), destination.name()));
                }
            }
        }catch(Throwable t){
            Log.err("[CampaignServer] Admin action failed.", t);
            player.sendMessage(I18n.get("campaign.error.unexpected", arc.util.Strings.getSimpleMessage(t)));
        }
    }

    private static void onSearch(Player player, String text){
        if(player == null || !player.admin) return;

        Seq<top.colorgarden.vote.CampaignVote.Choice> entries = top.colorgarden.vote.CampaignVote.search(
            top.colorgarden.vote.CampaignVote.Kind.research, text == null ? "" : text.trim(), 40, false);

        showEntries(player, Purpose.research, entries, 0, false);
    }

    // ---------------------------------------------------------------- vote settings

    private static void openSettings(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;
        top.colorgarden.ui.PanelManager.hide(player, main);

        CampaignConfig config = CampaignConfig.data();

        String[][] options = {
            {I18n.get("campaign.admin.window", (int)config.voteDuration), "-5", "+5"},
            {I18n.get("campaign.admin.push", (int)config.votePushSeconds), "-1", "+1"},
            {I18n.get("campaign.admin.timeout", (int)config.voteTimeout), "-1", "+1"},
            {I18n.get("campaign.admin.cooldown", (int)config.voteCooldown), "-1", "+1"},
            {I18n.get("campaign.admin.percent", (int)(config.votePercent * 100)), "-10", "+10"},
            {I18n.get("campaign.admin.minplayers", config.voteMinPlayers), "-1", "+1"},
            {I18n.get("campaign.admin.skipcd", (int)config.skipWaveCooldown), "-5", "+5"},
            {I18n.get("campaign.admin.afk", (int)config.afkSeconds), "-10", "+10"},
            {I18n.get("campaign.admin.unvoted", I18n.get("campaign.unvoted." + config.unvoted)),
                I18n.get("campaign.admin.cycle")},
            {I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")}
        };

        top.colorgarden.ui.PanelManager.show(player, settings, I18n.get("campaign.admin.vote"),
            I18n.get("campaign.admin.vote-hint"), options);
    }

    private static void onSettings(Player player, int option){
        if(option < 0 || !player.admin) return;

        CampaignConfig config = CampaignConfig.data();
        boolean changed = true;

        switch(option){
            //the label cells are dead keys; re-pushing keeps the dialog open
            case 0, 3, 6, 9, 12, 15, 18, 21 -> changed = false;
            case 1 -> config.voteDuration = clamp(config.voteDuration - 5f, 5f, 300f);
            case 2 -> config.voteDuration = clamp(config.voteDuration + 5f, 5f, 300f);
            case 4 -> config.votePushSeconds = clamp(config.votePushSeconds - 1f, 0f, Math.max(0f, config.voteDuration - 1f));
            case 5 -> config.votePushSeconds = clamp(config.votePushSeconds + 1f, 0f, Math.max(0f, config.voteDuration - 1f));
            case 7 -> config.voteTimeout = clamp(config.voteTimeout - 1f, 0f, maxTimeout());
            case 8 -> config.voteTimeout = clamp(config.voteTimeout + 1f, 0f, maxTimeout());
            case 10 -> config.voteCooldown = clamp(config.voteCooldown - 1f, 0f, 300f);
            case 11 -> config.voteCooldown = clamp(config.voteCooldown + 1f, 0f, 300f);
            case 13 -> config.votePercent = clamp(config.votePercent - 0.1f, 0.1f, 1f);
            case 14 -> config.votePercent = clamp(config.votePercent + 0.1f, 0.1f, 1f);
            case 16 -> config.voteMinPlayers = Math.max(1, config.voteMinPlayers - 1);
            case 17 -> config.voteMinPlayers = Math.min(100, config.voteMinPlayers + 1);
            case 19 -> config.skipWaveCooldown = clamp(config.skipWaveCooldown - 5f, 0f, 600f);
            case 20 -> config.skipWaveCooldown = clamp(config.skipWaveCooldown + 5f, 0f, 600f);
            case 22 -> config.afkSeconds = clamp(config.afkSeconds - 10f, 10f, 600f);
            case 23 -> config.afkSeconds = clamp(config.afkSeconds + 10f, 10f, 600f);
            //un-voted players: abstain -> yes -> no -> abstain
            case 25 -> config.unvoted = switch(config.unvoted){
                case "yes" -> "no";
                case "no" -> "abstain";
                default -> "yes";
            };
            case 24 -> changed = false;
            case 26 -> changed = false;
            case 27 -> changed = false;
            default -> changed = false;
        }

        if(changed){
            normalizeTimings(config);
            CampaignConfig.save();
        }

        if(option == 26){
            top.colorgarden.ui.PanelManager.hide(player, settings);
            openMain(player);
        }else if(option == 27){
            top.colorgarden.ui.PanelManager.hide(player, settings);
        }else{
            openSettings(player);
        }
    }

    /**
     * @return the longest idle timeout that can still take effect: the ballot is pushed at
     *         {@code voteDuration - votePushSeconds}, so a longer timeout would always be cut off by
     *         the end of the window and the setting would look dead.
     */
    /** @return the largest lead time that still leaves a window: one second below the duration. */
    private static float maxLead(){
        return Math.max(0f, CampaignConfig.data().voteDuration - 1f);
    }

    /** @return the largest idle timeout: one second below the lead time. */
    private static float maxTimeout(){
        return Math.max(0f, CampaignConfig.data().votePushSeconds - 1f);
    }

    /** Keeps the chain {@code timeout < lead < duration} intact after any edit. */
    private static void normalizeTimings(CampaignConfig config){
        config.voteDuration = Math.max(5f, config.voteDuration);
        config.votePushSeconds = clamp(config.votePushSeconds, 0f, Math.max(0f, config.voteDuration - 1f));
        config.voteTimeout = clamp(config.voteTimeout, 0f, Math.max(0f, config.votePushSeconds - 1f));
    }
    private static float clamp(float value, float min, float max){
        return Math.max(min, Math.min(max, value));
    }

    // ---------------------------------------------------------------- difficulty / rules

    private static void openDifficulty(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;
        top.colorgarden.ui.PanelManager.hide(player, main);

        String[] labels = new String[mindustry.game.Difficulty.all.length];
        for(int i = 0; i < labels.length; i++){
            labels[i] = I18n.get("campaign.difficulty." + mindustry.game.Difficulty.all[i].name());
        }

        Seq<String[]> rows = new Seq<>();
        rows.add(labels);
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, difficulty, I18n.get("campaign.menu.difficulty"),
            I18n.get("campaign.difficulty.current", I18n.get("campaign.difficulty." + SectorService.difficulty().name())),
            rows.toArray(String[].class));
    }

    private static void onDifficulty(Player player, int option){
        if(option < 0 || !player.admin) return;

        int count = mindustry.game.Difficulty.all.length;
        if(option < count){
            mindustry.game.Difficulty value = SectorService.setDifficulty(mindustry.game.Difficulty.all[option].name());
            if(value != null){
                player.sendMessage(I18n.get("campaign.difficulty.set", I18n.get("campaign.difficulty." + value.name())));
            }
            openDifficulty(player);
        }else if(option == count){
            top.colorgarden.ui.PanelManager.hide(player, difficulty);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, difficulty);
        }
    }

    private static final String[] ruleNames = {"invasion", "fog", "hidespawns", "randomwaveai", "rtsai", "pausedisabled", "clearonlose", "reactorexplosions"};

    private static void openRules(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;
        top.colorgarden.ui.PanelManager.hide(player, main);

        Seq<String[]> rows = new Seq<>();
        for(int i = 0; i < ruleNames.length; i += 2){
            String left = toggle(ruleNames[i]);
            if(i + 1 < ruleNames.length){
                rows.add(new String[]{left, toggle(ruleNames[i + 1])});
            }else{
                //odd count: a single cell, otherwise the empty second slot shifts every index after it
                rows.add(new String[]{left});
            }
        }
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, rules, I18n.get("campaign.rule.header"), "",
            rows.toArray(String[].class));
    }

    private static String toggle(String rule){
        String name = I18n.get("campaign.rule.name." + rule);
        return (SectorService.currentRule(rule) ? "[green]" : "[scarlet]") + name;
    }

    private static void onRules(Player player, int option){
        if(option < 0 || !player.admin) return;

        if(option < ruleNames.length){
            SectorService.toggleRule(ruleNames[option], null);
            CampaignConfig.save();
            openRules(player);
        }else if(option == ruleNames.length){
            top.colorgarden.ui.PanelManager.hide(player, rules);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, rules);
        }
    }

    // ---------------------------------------------------------------- helpers


    /** Drops per-player state. */
    public static void forget(@Nullable Player player){
        if(player != null) states.remove(player);
    }

    // ---------------------------------------------------------------- core type

    private static void openCoreTypes(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;

        //planets that disallow launch schematics (Erekir) always start from their own fixed core, so
        //offering a core list here would only pretend to change something
        mindustry.type.Sector current = SectorService.current();
        if(current != null && !current.allowLaunchSchematics()){
            player.sendMessage(I18n.get("campaign.core.planet-disallows", current.planet.localizedName));
            return;
        }

        top.colorgarden.ui.PanelManager.hide(player, main);

        var cores = top.colorgarden.core.CoreBlueprints.unlockedCores(SectorService.planet());

        Seq<String[]> rows = new Seq<>();
        for(var core : cores){
            rows.add(new String[]{core.localizedName + " (" + core.name + ")"});
        }
        rows.add(new String[]{I18n.get("campaign.core.type-reset"), I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, coreType, I18n.get("campaign.admin.coretype"),
            top.colorgarden.core.CoreBlueprints.describe(), rows.toArray(String[].class));
    }

    private static void onCoreType(Player player, int option){
        if(option < 0 || !player.admin) return;

        var cores = top.colorgarden.core.CoreBlueprints.unlockedCores(SectorService.planet());
        int count = cores.size;

        if(option < count){
            top.colorgarden.core.CoreBlueprints.select(cores.get(option).name);
            player.sendMessage(I18n.get("campaign.core.type-set", top.colorgarden.core.CoreBlueprints.describe()));
            openCoreTypes(player);
        }else if(option == count){
            top.colorgarden.core.CoreBlueprints.select(null);
            player.sendMessage(I18n.get("campaign.core.type-set", top.colorgarden.core.CoreBlueprints.describe()));
            openCoreTypes(player);
        }else if(option == count + 1){
            top.colorgarden.ui.PanelManager.hide(player, coreType);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, coreType);
        }
    }

    // ---------------------------------------------------------------- abandon

    private static void askAbandon(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;
        top.colorgarden.ui.PanelManager.hide(player, main);

        Sector current = SectorService.current();
        if(current == null){
            player.sendMessage(I18n.get("campaign.msg.not-playing"));
            return;
        }

        String message = I18n.get("campaign.admin.abandon-confirm", current.name())
            + "\n" + I18n.get("campaign.admin.abandon-hint");

        String[][] options = {
            {I18n.get("campaign.admin.abandon-yes"), I18n.get("campaign.menu.cancel")}
        };

        top.colorgarden.ui.PanelManager.show(player, abandon, I18n.get("campaign.admin.abandon"), message, options);
    }

    /**
     * Abandons the current sector the way vanilla does: killing every core ends the game, and the
     * game-over handler decides whether the sector is cleared. Nothing else is touched.
     */
    private static void onAbandon(Player player, int option){
        if(option < 0 || !player.admin) return;
        top.colorgarden.ui.PanelManager.hide(player, abandon);
        if(option != 0) return;

        Sector current = SectorService.current();
        if(current == null || !mindustry.Vars.state.isGame()){
            player.sendMessage(I18n.get("campaign.msg.not-playing"));
            return;
        }

        player.sendMessage(I18n.get("campaign.admin.abandoning", current.name()));

        try{
            for(mindustry.gen.Building core : mindustry.Vars.state.rules.defaultTeam.cores().copy()){
                core.kill();
            }
        }catch(Throwable t){
            player.sendMessage("[scarlet]" + I18n.get("campaign.admin.abandon-failed", String.valueOf(t.getMessage())));
        }
    }

    // ---------------------------------------------------------------- skip waves

    /** Presets offered above the free-form input. */
    private static final int[] skipPresets = {1, 2, 3, 5, 10};

    /** Opens the wave-skip picker: presets plus a text input for any number. */
    private static void openSkip(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;
        Log.info("[CampaignServer] skip menu requested by @ (open=@)", player.name, top.colorgarden.ui.PanelManager.openCount(player));
        top.colorgarden.ui.PanelManager.hide(player, main);
        top.colorgarden.ui.PanelManager.hide(player, skip);

        Seq<String[]> rows = new Seq<>();
        for(int i = 0; i < skipPresets.length; i += 2){
            String left = I18n.get("campaign.wave.skip-label", skipPresets[i]);
            String right = i + 1 < skipPresets.length
                ? I18n.get("campaign.wave.skip-label", skipPresets[i + 1]) : "";
            rows.add(right.isEmpty() ? new String[]{left} : new String[]{left, right});
        }
        rows.add(new String[]{I18n.get("campaign.wave.skip-custom")});
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, skip, I18n.get("campaign.wave.skipmenu-title"),
            I18n.get("campaign.wave.skipmenu-hint", mindustry.Vars.state.wave,
                Math.min(CampaignCommands.MAX_SKIP_WAVES, CampaignCommands.remainingWaves())),
            rows.toArray(String[].class));
    }

    private static void onSkip(Player player, int option){
        if(option < 0 || player == null || player.con == null || !player.admin) return;
        Log.info("[CampaignServer] skip menu option @ picked by @", option, player.name);

        //the rows hold exactly one button per preset; the old (n+1)/2*2 padded to a full row and put every
        //follow-up button one index off (custom opened the number input, back closed the panel)
        int slots = skipPresets.length;
        if(option < slots){
            executeSkip(player, skipPresets[option]);
            return;
        }

        int rest = option - slots;
        if(rest == 0){
            top.colorgarden.ui.PanelManager.ask(player, skipInput, I18n.get("campaign.wave.skip-input-title"),
                I18n.get("campaign.wave.skip-input-message",
                    Math.min(CampaignCommands.MAX_SKIP_WAVES, CampaignCommands.remainingWaves())),
                3, "1", false);
        }else if(rest == 1){
            top.colorgarden.ui.PanelManager.hide(player, skip);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, skip);
        }
    }

    /** Free-form entry: the dialog hands over whatever the admin typed. */
    private static void onSkipInput(Player player, String text){
        if(player == null || text == null || text.trim().isEmpty()) return;

        try{
            executeSkip(player, Integer.parseInt(text.trim()));
        }catch(NumberFormatException e){
            player.sendMessage("[scarlet]" + I18n.get("campaign.wave.invalid-count", text.trim(),
                CampaignCommands.MAX_SKIP_WAVES));
            openSkip(player);
        }
    }

    private static void executeSkip(Player player, int count){
        String problem = CampaignCommands.skipWaves(player, count);
        if(problem != null){
            player.sendMessage("[scarlet]" + problem);
        }else{
            player.sendMessage(I18n.get("campaign.wave.skipped",
                CampaignCommands.clampWaveCount(count), mindustry.Vars.state.wave));
        }
        top.colorgarden.ui.PanelManager.hide(player, skip);
    }}
