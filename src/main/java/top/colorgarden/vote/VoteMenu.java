// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 colorgarden <colorgarden@outlook.com>

package top.colorgarden.vote;

import top.colorgarden.core.ResearchService;
import top.colorgarden.util.I18n;

import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Time;
import arc.util.Nullable;
import mindustry.ctype.UnlockableContent;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.type.ItemStack;
import mindustry.ui.Menus;

/**
 * Native vote dialogs, sent with {@code Call#followUpMenu} so a vanilla client shows them without a
 * client mod.
 *
 * <p>The server registers a handful of menus once; every dialog instance is pushed with one of those
 * ids, and a click comes back as {@code Menus.menuChoose(player, menuId, option)}. Per-player state
 * (which kind and page the list shows, which target awaits confirmation) lives in maps here.</p>
 *
 * <p>The chat commands and the {@code 1}/{@code 0} ballots keep working; these dialogs are an
 * additional, optional front end.</p>
 */
public class VoteMenu{
    /** Six rows per page; research is laid out two per row, so it fits twelve entries. */
    private static int perPage(CampaignVote.Kind kind){
        return kind == CampaignVote.Kind.research ? 12 : 6;
    }

    /** Which vote each player is currently answering. */
    private static final arc.struct.ObjectMap<Player, CampaignVote.Vote> viewing = new arc.struct.ObjectMap<>();
    /** Per player: whether numbered sectors are listed in the sector picker. */
    private static final arc.struct.ObjectMap<Player, Boolean> numberedView = new arc.struct.ObjectMap<>();
    /** Pages that only explain that nothing can be picked right now. */
    private static final arc.struct.ObjectMap<Player, ListState> emptyStates = new arc.struct.ObjectMap<>();

    private static final top.colorgarden.ui.PanelManager.Panel main =
        top.colorgarden.ui.PanelManager.menu("vote.main", VoteMenu::onMain);
    private static final top.colorgarden.ui.PanelManager.Panel list =
        top.colorgarden.ui.PanelManager.menu("vote.list", VoteMenu::onList);
    private static final top.colorgarden.ui.PanelManager.Panel confirm =
        top.colorgarden.ui.PanelManager.menu("vote.confirm", VoteMenu::onConfirm);
    private static final top.colorgarden.ui.PanelManager.Panel ballot =
        top.colorgarden.ui.PanelManager.menu("vote.ballot", VoteMenu::onVote);
    private static final top.colorgarden.ui.PanelManager.Panel search =
        top.colorgarden.ui.PanelManager.input("vote.search", VoteMenu::onSearch);
    private static final top.colorgarden.ui.PanelManager.Panel difficulty =
        top.colorgarden.ui.PanelManager.menu("vote.difficulty", VoteMenu::onDifficulty);
    private static final top.colorgarden.ui.PanelManager.Panel ruleMenu =
        top.colorgarden.ui.PanelManager.menu("vote.rules", VoteMenu::onRules);
    /** Sub-menu that lists the tech tree roots so the player picks one instead of cycling. */
    private static final top.colorgarden.ui.PanelManager.Panel tree =
        top.colorgarden.ui.PanelManager.menu("vote.tree", VoteMenu::onTreePick);
    private static final top.colorgarden.ui.PanelManager.Panel runningList =
        top.colorgarden.ui.PanelManager.menu("vote.running", VoteMenu::onVotes);
    private static final top.colorgarden.ui.PanelManager.Panel waveSkip =
        top.colorgarden.ui.PanelManager.menu("vote.wave-skip", VoteMenu::onWaveSkip);
    private static final top.colorgarden.ui.PanelManager.Panel waveSkipInput =
        top.colorgarden.ui.PanelManager.input("vote.wave-skip-input", VoteMenu::onWaveSkipInput);

    private static final ObjectMap<Player, ListState> listStates = new ObjectMap<>();
    private static final ObjectMap<Player, Pending> pending = new ObjectMap<>();
    /** The list a player was on when they opened the tech tree picker. */
    private static final ObjectMap<Player, ListState> treePickStates = new ObjectMap<>();

    /** Which list a player is looking at, and which page. */
    private static class ListState{
        CampaignVote.Kind kind;
        String query = "";
        int page;
        boolean showAll;
        /** Sector picker only: list numbered sectors as well. */
        boolean numbered;
        /** Research picker only: which tech tree root the list is limited to, null for all of them. */
        mindustry.content.TechTree.TechNode tree;
        /** Sector picker only: list this planet when the player arrived from the planet picker. */
        mindustry.type.Planet planet;
        /** True when this state belongs to the "nothing to pick" page. */
        boolean placeholder;
        Seq<String> entries = new Seq<>();
    }

    /** A target the player already picked and now has to confirm. */
    private static class Pending{
        CampaignVote.Kind kind;
        String target;
        String label;
        /** True when the confirm was opened from a target list, so it can return there. */
        boolean fromList;
        String query = "";
        int page;
        boolean showAll;
    }

    /**
     * @return the cost / progress block for a research dialog, or "" for the other kinds.
     */
    private static String costBlock(CampaignVote.Kind kind, String target){
        if(kind != CampaignVote.Kind.research) return "";

        UnlockableContent content = ResearchService.find(target);
        if(content == null) return "";

        Seq<ItemStack> missing = ResearchService.missing(content);

        StringBuilder builder = new StringBuilder();
        builder.append("\n").append(I18n.get("campaign.menu.cost",
            ResearchService.formatStacks(seqOf(ResearchService.requirements(content)))));

        Seq<ItemStack> paid = seqOf(ResearchService.progress(content));
        paid.removeAll(stack -> stack == null || stack.amount <= 0);
        if(!paid.isEmpty()){
            builder.append("\n").append(I18n.get("campaign.menu.paid", ResearchService.formatStacks(paid)));
        }

        if(missing.isEmpty()){
            builder.append("\n").append(I18n.get("campaign.menu.ready"));
        }else{
            builder.append("\n").append(I18n.get("campaign.menu.missing", ResearchService.formatStacks(missing)));
            builder.append("\n").append(I18n.get(ResearchService.affordable(content)
                ? "campaign.menu.affordable" : "campaign.menu.not-affordable"));
        }

        return builder.toString();
    }

    private static Seq<ItemStack> seqOf(ItemStack[] stacks){
        Seq<ItemStack> out = new Seq<>();
        if(stacks != null) out.addAll(stacks);
        return out;
    }

    /** Opens the category picker. */
    public static void openMain(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        CampaignVote.Vote vote = CampaignVote.active();
        String message = I18n.get("campaign.menu.main-message",
            vote == null ? I18n.get("campaign.vote.info-none") : CampaignVote.describe(vote));

        //labels and indices both come from the shared table, so the button the client shows and the
        //branch that runs can never disagree
        top.colorgarden.ui.PanelManager.show(player, main, I18n.get("campaign.menu.title"), message, top.colorgarden.ui.CampaignActions.vote().labels());
    }

    /** Pushes the ballot of every running vote to the players that still have to cast one. */
    public static void pushVote(){
        for(CampaignVote.Vote vote : CampaignVote.activeVotes()){
            pushVote(vote);
        }
    }

    /** Pushes one vote's ballot to everyone who has not voted on it yet. */
    public static void pushVote(CampaignVote.Vote vote){
        if(!top.colorgarden.ui.PanelManager.available() || vote == null) return;

        //idle players are not asked; their vote cannot be required anyway
        for(Player player : Groups.player){
            if(!top.colorgarden.core.ActivityTracker.isAfk(player)) pushVoteTo(player, vote);
        }
    }

    /** Pushes the ballot to one player, unless they already voted on it. */
    public static void pushVoteTo(Player player){
        pushVoteTo(player, CampaignVote.active());
    }

    public static void pushVoteTo(Player player, @Nullable CampaignVote.Vote vote){
        if(player == null || vote == null) return;

        //the player answers whichever vote they were shown
        viewing.put(player, vote);
        //the ballot is built in the player's own language
        I18n.withLocale(I18n.localeOf(player), () -> pushVoteToLocalized(player, vote));
    }

    private static void pushVoteToLocalized(Player player, CampaignVote.Vote vote){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || vote == null) return;

        if(!CampaignVote.activeVotes().contains(vote)) return;

        //the starter already counted a yes, so the ballot is only pushed to everyone else
        if(vote.starterUuid != null && vote.starterUuid.equals(player.uuid())) return;
        if(vote.yes.contains(player.uuid()) || vote.no.contains(player.uuid())
            || vote.abstain.contains(player.uuid())) return;

        String message = I18n.get("campaign.menu.vote-message", CampaignVote.describe(vote),
            vote.yes.size, vote.required(), vote.no.size, vote.secondsLeft())
            + costBlock(vote.kind, vote.arg);

        String[][] options = {
            {I18n.get("campaign.menu.vote-yes"), I18n.get("campaign.menu.vote-no")},
            {I18n.get("campaign.menu.vote-abstain")},
            {I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")}
        };

        top.colorgarden.ui.PanelManager.show(player, ballot, I18n.get("campaign.menu.vote-title"), message, options);
    }

    /** Closes the ballot for one player, right after they voted. */
    public static void hideVote(Player player){
        if(player != null) viewing.remove(player);
        top.colorgarden.ui.PanelManager.hide(player, ballot);
    }

    /**
     * Keeps the countdown on the open ballots alive.
     *
     * <p>{@code followUpMenu} is a snapshot, and the client replaces a dialog when the same menu id is
     * sent again, so re-sending the ballot once a second is what makes the remaining time tick instead
     * of freezing at the value it was opened with.</p>
     */
    public static void tick(){
        long now = Time.millis();
        if(now - lastBallotTick < 1000L) return;
        lastBallotTick = now;

        if(viewing.isEmpty()) return;

        //copy first: pushVoteTo writes into the same map
        Seq<Player> players = new Seq<>();
        Seq<CampaignVote.Vote> votes = new Seq<>();
        for(arc.struct.ObjectMap.Entry<Player, CampaignVote.Vote> entry : viewing){
            if(entry.key == null || entry.value == null) continue;
            players.add(entry.key);
            votes.add(entry.value);
        }

        for(int i = 0; i < players.size; i++){
            Player player = players.get(i);
            CampaignVote.Vote vote = votes.get(i);
            if(player.con == null) continue;
            if(!CampaignVote.activeVotes().contains(vote)) continue;
            pushVoteTo(player, vote);
        }
    }

    /** Timestamp of the last ballot refresh, so the ticker runs once a second. */
    private static long lastBallotTick;

    /**
     * Closes the ballot of one finished vote.
     *
     * <p>Every ballot shares the {@code voteId} dialog, so the old version cleared {@code viewing} and
     * hid that id for everybody - which also closed the ballots of votes that were still running, and
     * {@link #tick()} only redraws players that are still registered here. Those votes stayed invisible
     * until someone clicked, so they could time out with the votes they already had.</p>
     *
     * @param finished the vote that just ended; entries pointing at other votes are left alone
     */
    public static void hideVote(@Nullable CampaignVote.Vote finished){
        if(!top.colorgarden.ui.PanelManager.available()) return;

        //collect first: removing while iterating the same map is not allowed
        Seq<Player> closing = new Seq<>();
        for(arc.struct.ObjectMap.Entry<Player, CampaignVote.Vote> entry : viewing){
            if(entry.key == null) continue;
            if(entry.value == null || entry.value == finished) closing.add(entry.key);
        }

        for(Player player : closing){
            viewing.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, ballot);
        }
    }

    // ---------------------------------------------------------------- click handlers


    private static void onMain(Player player, int option){
        if(option < 0) return; //closed with back/ESC

        //the index is resolved through the same table that produced the labels
        top.colorgarden.ui.CampaignActions.Do action = top.colorgarden.ui.CampaignActions.vote().at(option);
        if(action == null || action == top.colorgarden.ui.CampaignActions.Do.close){
            top.colorgarden.ui.PanelManager.hide(player, main);
            return;
        }

        switch(action){
            case sector -> showList(player, CampaignVote.Kind.sector, "", 0);
            case research -> showList(player, CampaignVote.Kind.research, "", 0);
            case planet -> showList(player, CampaignVote.Kind.planet, "", 0);
            case destination -> showList(player, CampaignVote.Kind.destination, "", 0);
            case redirect -> askConfirm(player, CampaignVote.Kind.redirect, "",
                I18n.get("campaign.menu.redirect"));
            case pause -> {
                mindustry.core.GameState state = mindustry.Vars.state;
                String label = I18n.get(state.isPaused() ? "campaign.pause.resume" : "campaign.pause.pause");
                askConfirm(player, CampaignVote.Kind.pause, "", label);
            }
            case wave -> {
                if(!mindustry.Vars.state.isGame()){
                    player.sendMessage(I18n.get("campaign.msg.not-playing"));
                }else{
                    openWaveSkip(player);
                }
            }
            case abandon -> {
                mindustry.type.Sector current = top.colorgarden.core.SectorService.current();
                if(current == null){
                    player.sendMessage(I18n.get("campaign.msg.not-playing"));
                }else{
                    askConfirm(player, CampaignVote.Kind.abandon, "", I18n.get("campaign.vote.abandon-label", current.name()));
                }
            }
            case info -> openVotes(player);
            default -> top.colorgarden.ui.PanelManager.hide(player, main);
        }
    }

    /** Admin only: the vanilla difficulty picker. */
    private static void openDifficulty(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;

        top.colorgarden.ui.PanelManager.hide(player, main);

        Seq<String[]> rows = new Seq<>();
        String[] labels = new String[mindustry.game.Difficulty.all.length];
        for(int i = 0; i < labels.length; i++){
            labels[i] = I18n.get("campaign.difficulty." + mindustry.game.Difficulty.all[i].name());
        }
        rows.add((String[])labels);
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        String message = I18n.get("campaign.difficulty.current",
            I18n.get("campaign.difficulty." + top.colorgarden.core.SectorService.difficulty().name()));

        top.colorgarden.ui.PanelManager.show(player, difficulty, I18n.get("campaign.menu.difficulty"), message,
            rows.toArray(String[].class));
    }

    private static void onDifficulty(Player player, int option){
        if(option < 0) return;

        int count = mindustry.game.Difficulty.all.length;
        if(option < count){
            mindustry.game.Difficulty value = top.colorgarden.core.SectorService.setDifficulty(mindustry.game.Difficulty.all[option].name());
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

    /** Admin only: the vanilla campaign rule toggles. */
    private static void openRules(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null || !player.admin) return;

        top.colorgarden.ui.PanelManager.hide(player, main);

        String[] rules = {"invasion", "fog", "hidespawns", "randomwaveai", "rtsai", "pausedisabled"};
        Seq<String[]> rows = new Seq<>();
        rows.add(new String[]{toggleLabel(rules[0]), toggleLabel(rules[1])});
        rows.add(new String[]{toggleLabel(rules[2]), toggleLabel(rules[3])});
        rows.add(new String[]{toggleLabel(rules[4]), toggleLabel(rules[5])});
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, ruleMenu, I18n.get("campaign.rule.header"), "",
            rows.toArray(String[].class));
    }

    private static String toggleLabel(String rule){
        String name = I18n.get("campaign.rule.name." + rule);
        return top.colorgarden.core.SectorService.currentRule(rule)
            ? "[green]" + name
            : "[scarlet]" + name;
    }

    private static void onRules(Player player, int option){
        if(option < 0) return;

        String[] rules = {"invasion", "fog", "hidespawns", "randomwaveai", "rtsai", "pausedisabled"};
        if(option < rules.length){
            top.colorgarden.core.SectorService.toggleRule(rules[option], null);
            openRules(player);
        }else if(option == rules.length){
            top.colorgarden.ui.PanelManager.hide(player, ruleMenu);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, ruleMenu);
        }
    }

    private static void showList(Player player, CampaignVote.Kind kind, String query, int page, boolean showAll){
        showList(player, kind, query, page, showAll, null, null);
    }

    /**
     * @param tree research picker only: limit the list to one tech tree root, null for all of them.
     *             Mirrors the vanilla research dialog, which switches between {@code TechTree.roots}
     *             because a mod can ship trees whose roots are not attached to any planet.
     */
    private static void showList(Player player, CampaignVote.Kind kind, String query, int page, boolean showAll,
                                 @Nullable mindustry.content.TechTree.TechNode tree){
        showList(player, kind, query, page, showAll, tree, null);
    }

    /**
     * @param planet sector picker only: list this planet instead of the one being played. The planet
     *               picker hands its choice over here, so a player picks the planet first and the exact
     *               sector second, instead of jumping straight into that planet's last-played sector.
     */
    private static void showList(Player player, CampaignVote.Kind kind, String query, int page, boolean showAll,
                                 @Nullable mindustry.content.TechTree.TechNode tree, @Nullable mindustry.type.Planet planet){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        //the category picker stays open underneath otherwise
        top.colorgarden.ui.PanelManager.hide(player, main);

        boolean numbered = kind == CampaignVote.Kind.sector && numberedView.get(player, false);
        Seq<String> found = CampaignVote.search(kind, query, 200, showAll, numbered, tree, planet);
        if(found.isEmpty()){
            //never close the menu here: the filters have to stay usable so the prerequisites of
            //locked entries can be inspected
            showEmpty(player, kind, query, showAll, numbered);
            return;
        }

        int size = perPage(kind);
        int pages = Math.max(1, (found.size + size - 1) / size);
        int current = Math.max(0, Math.min(page, pages - 1));

        ListState state = new ListState();
        state.kind = kind;
        state.query = query;
        state.page = current;
        state.showAll = showAll;
        state.numbered = numbered;
        state.tree = tree;
        state.planet = planet;
        state.entries = found;
        listStates.put(player, state);

        int start = current * size;
        int end = Math.min(found.size, start + size);

        Seq<String[]> rows = new Seq<>();

        //research has hundreds of entries, so it is laid out two per row; the flat button order stays
        //the same (row-major), which is why onList can still index entries directly
        if(kind == CampaignVote.Kind.research){
            for(int i = start; i < end; i += 2){
                String left = found.get(i);
                String right = i + 1 < end ? found.get(i + 1) : "";
                rows.add(right.isEmpty() ? new String[]{left} : new String[]{left, right});
            }
        }else{
            for(int i = start; i < end; i++){
                rows.add(new String[]{found.get(i)});
            }
        }
        //sector picker only: a per-player filter for the numbered sectors, like the ready/all switch
        int extra = 0;
        if(kind == CampaignVote.Kind.sector){
            rows.add(new String[]{I18n.get(numbered ? "campaign.menu.hide-numbered" : "campaign.menu.show-numbered")});
            extra = 1;
        }

        //research picker only: opens a sub-menu with every tree, like the vanilla research dialog.
        //Cycling through them in place was confusing, and a single root has nothing to switch to.
        int treeRow = -1;
        if(kind == CampaignVote.Kind.research && treeSwitchable()){
            treeRow = rows.size;
            String treeLabel = tree == null ? I18n.get("campaign.menu.tech-tree-none") : tree.localizedName();
            rows.add(new String[]{I18n.get("campaign.menu.tech-tree", treeLabel)});
        }

        rows.add(new String[]{I18n.get("campaign.menu.prev"), I18n.get("campaign.menu.next")});
        rows.add(new String[]{I18n.get("campaign.menu.search"),
            I18n.get(showAll ? "campaign.menu.show-ready" : "campaign.menu.show-all")});
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        String message = I18n.get("campaign.menu.list-message", current + 1, pages,
            I18n.get("campaign.vote.kind." + kind.name()),
            I18n.get(showAll ? "campaign.menu.mode-all" : "campaign.menu.mode-ready"));

        top.colorgarden.ui.PanelManager.show(player, list, I18n.get("campaign.menu.list-title"), message,
            rows.toArray(String[].class));
    }

    // ---------------------------------------------------------------- tech tree picker

    /**
     * Lists every tech tree root so the player picks one directly.
     *
     * <p>The vanilla research dialog does the same: it lists {@code TechTree.roots} as buttons rather
     * than cycling through them. Cycling in place gave no feedback about what the next press would
     * select, and an extra "all trees" entry made the list harder to reason about.</p>
     */
    private static void openTreePick(Player player, ListState state){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        top.colorgarden.ui.PanelManager.hide(player, list);
        top.colorgarden.ui.PanelManager.hide(player, tree);

        Seq<mindustry.content.TechTree.TechNode> roots = mindustry.content.TechTree.roots;

        Seq<String[]> rows = new Seq<>();
        for(int i = 0; i < roots.size; i++){
            mindustry.content.TechTree.TechNode node = roots.get(i);
            String mark = node == state.tree ? " [green]>[]" : "";
            rows.add(new String[]{node.localizedName() + mark});
        }
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        treePickStates.put(player, state);
        top.colorgarden.ui.PanelManager.show(player, tree, I18n.get("campaign.menu.tech-tree-title"),
            I18n.get("campaign.menu.tech-tree-message"), rows.toArray(String[].class));
    }

    private static void onTreePick(Player player, int option){
        if(option < 0 || player == null || player.con == null) return;

        ListState state = treePickStates.get(player);
        if(state == null){
            top.colorgarden.ui.PanelManager.hide(player, tree);
            return;
        }

        Seq<mindustry.content.TechTree.TechNode> roots = mindustry.content.TechTree.roots;
        if(option < roots.size){
            treePickStates.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, tree);
            showList(player, state.kind, state.query, 0, state.showAll, roots.get(option));
        }else if(option == roots.size){
            treePickStates.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, tree);
            //back returns to the list it came from, keeping the current tree filter
            showList(player, state.kind, state.query, state.page, state.showAll, state.tree);
        }else{
            treePickStates.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, tree);
            listStates.remove(player);
        }
    }

    /** @return true when more than one tech tree root is available ({@code ResearchDialog}'s condition). */
    private static boolean treeSwitchable(){
        return mindustry.content.TechTree.roots.size > 1;
    }

    private static void showList(Player player, CampaignVote.Kind kind, String query, int page){
        showList(player, kind, query, page, false);
    }

    /** @return a page that says there is nothing to pick, keeping the filters usable. */
    private static void showEmpty(Player player, CampaignVote.Kind kind, String query, boolean showAll, boolean numbered){
        top.colorgarden.ui.PanelManager.hide(player, main);
        top.colorgarden.ui.PanelManager.hide(player, list);

        ListState state = new ListState();
        state.kind = kind;
        state.query = query;
        state.showAll = showAll;
        state.numbered = numbered;
        state.placeholder = true;
        emptyStates.put(player, state);

        Seq<String[]> rows = new Seq<>();
        rows.add(new String[]{I18n.get("campaign.menu.no-target", I18n.get("campaign.vote.kind." + kind.name()))});
        rows.add(new String[]{I18n.get(showAll ? "campaign.menu.show-ready" : "campaign.menu.show-all")});
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, list, I18n.get("campaign.menu.list-title"),
            I18n.get(showAll ? "campaign.menu.mode-all" : "campaign.menu.mode-ready"), rows.toArray(String[].class));
    }

    /** @return true when the click on the "nothing to pick" page was handled. */
    private static boolean handleEmpty(Player player, int option){
        ListState state = emptyStates.get(player);
        if(state == null) return false;

        switch(option){
            case 0 -> showEmpty(player, state.kind, state.query, state.showAll, state.numbered);
            case 1 -> {
                emptyStates.remove(player);
                showList(player, state.kind, state.query, 0, !state.showAll);
            }
            case 2 -> {
                emptyStates.remove(player);
                top.colorgarden.ui.PanelManager.hide(player, list);
                openMain(player);
            }
            default -> {
                emptyStates.remove(player);
                top.colorgarden.ui.PanelManager.hide(player, list);
            }
        }

        return true;
    }
    private static void onList(Player player, int option){
        if(option < 0) return; //closed with back/ESC
        if(handleEmpty(player, option)) return;

        ListState state = listStates.get(player);
        if(state == null) return;

        int size = perPage(state.kind);
        int start = state.page * size;
        int shown = Math.min(state.entries.size, start + size) - start;

        if(option < shown){
            String label = state.entries.get(start + option);
            //entries are "显示名 (id)"; the id inside the parentheses is what the resolver accepts
            String target = inside(label);

            //planet picker: do not jump into the planet straight away. List its sectors so the player
            //picks the exact one - a planet's "last played" sector is often not the one they want, and a
            //mod planet may gate its start sector behind a prerequisite on another planet.
            if(state.kind == CampaignVote.Kind.planet){
                mindustry.type.Planet chosen = top.colorgarden.core.SectorService.planetByName(target);
                if(chosen == null){
                    player.sendMessage(I18n.get("campaign.planet.invalid", target));
                    return;
                }
                showList(player, CampaignVote.Kind.sector, "", 0, state.showAll, null, chosen);
                return;
            }

            //a locked sector must not even reach the confirm page: say what is missing and stay in the
            //list, otherwise "show all" would look like every sector is selectable
            if(state.kind == CampaignVote.Kind.sector
                && top.colorgarden.config.CampaignConfig.data().enforceSectorUnlock
                && !top.colorgarden.core.SectorService.canEnter(top.colorgarden.core.SectorService.resolve(target))){
                mindustry.type.Sector locked = top.colorgarden.core.SectorService.resolve(target);
                player.sendMessage(I18n.get("campaign.vote.sector-locked-click", locked == null ? target : locked.name()));
                String hint = locked == null ? "" : top.colorgarden.core.SectorService.launchHint(locked);
                if(!hint.isEmpty()) player.sendMessage("[scarlet]" + hint);
                return;
            }

            top.colorgarden.ui.PanelManager.hide(player, list);

            //every vote asks once more before it starts
            askConfirm(player, state.kind, target, label);
            return;
        }

        int extra = state.kind == CampaignVote.Kind.sector ? 1 : 0;
        //the research list may carry a tech-tree switch row right after the entries
        boolean hasTreeRow = state.kind == CampaignVote.Kind.research && treeSwitchable();
        int treeOffset = hasTreeRow ? 1 : 0;

        if(extra > 0 && option == shown){
            numberedView.put(player, !state.numbered);
            showList(player, state.kind, state.query, 0, state.showAll);
        }else if(hasTreeRow && option == shown + extra){
            openTreePick(player, state);
        }else if(option == shown + extra + treeOffset){
            showList(player, state.kind, state.query, state.page - 1, state.showAll, state.tree);
        }else if(option == shown + extra + treeOffset + 1){
            showList(player, state.kind, state.query, state.page + 1, state.showAll, state.tree);
        }else if(option == shown + extra + treeOffset + 2){
            top.colorgarden.ui.PanelManager.ask(player, search, I18n.get("campaign.menu.search-title"),
                I18n.get("campaign.menu.search-message"), 32, state.query, false);
        }else if(option == shown + extra + treeOffset + 3){
            showList(player, state.kind, state.query, 0, !state.showAll, state.tree);
        }else if(option == shown + extra + treeOffset + 4){
            top.colorgarden.ui.PanelManager.hide(player, list);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, list);
            listStates.remove(player);
        }
    }

    private static void askConfirm(Player player, CampaignVote.Kind kind, String target, String label){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        top.colorgarden.ui.PanelManager.hide(player, main);
        top.colorgarden.ui.PanelManager.hide(player, list);

        Pending entry = new Pending();
        entry.kind = kind;
        entry.target = target;
        entry.label = label;

        //remember where the player came from, so confirming or cancelling returns there
        ListState origin = listStates.get(player);
        if(origin != null){
            entry.fromList = origin.kind == kind;
            entry.query = origin.query;
            entry.page = origin.page;
            entry.showAll = origin.showAll;
        }

        pending.put(player, entry);

        String message = I18n.get("campaign.menu.confirm-message", label,
            CampaignVote.requiredVotes(),
            Math.max(1, top.colorgarden.core.ActivityTracker.activeCount())) + costBlock(kind, target);

        String[][] options = {
            {I18n.get("campaign.menu.confirm"), I18n.get("campaign.menu.cancel")}
        };

        top.colorgarden.ui.PanelManager.show(player, confirm, I18n.get("campaign.menu.confirm-title"), message, options);
    }

    private static void onConfirm(Player player, int option){
        if(option < 0) return; //closed with back/ESC

        Pending entry = pending.remove(player);
        top.colorgarden.ui.PanelManager.hide(player, confirm);

        if(entry == null) return;

        if(option != 0){
            //cancel: back to where the player came from
            reopen(player, entry);
            return;
        }

        String problem = CampaignVote.start(player, entry.kind, entry.target);
        if(problem != null) player.sendMessage("[scarlet]" + problem);

        //the vote is running: keep the dialogs closed (a launch setup may have taken over)
    }

    /** Returns the player to the list they picked from, or to the vote main menu. */
    private static void reopen(Player player, Pending entry){
        if(entry.fromList){
            //the tech-tree filter has to survive a round trip through the confirm page
            mindustry.content.TechTree.TechNode tree = null;
            if(entry.kind == CampaignVote.Kind.research){
                ListState remembered = listStates.get(player);
                tree = remembered == null ? null : remembered.tree;
            }
            showList(player, entry.kind, entry.query, entry.page, entry.showAll, tree);
        }else{
            openMain(player);
        }
    }
    private static void onVote(Player player, int option){
        //closed with back/ESC: stop the countdown ticker for this player
        if(option < 0){
            viewing.remove(player);
            return;
        }

        CampaignVote.Vote vote = viewing.get(player);

        //the vote may have been settled or cancelled while the ballot was on screen
        if(vote == null || !CampaignVote.activeVotes().contains(vote)){
            viewing.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, ballot);
            player.sendMessage(I18n.get("campaign.vote.no-vote"));
            return;
        }

        if(option == 0 || option == 1 || option == 2){
            String problem = CampaignVote.cast(player, option == 0 ? "y" : option == 1 ? "n" : "a", vote);
            if(problem != null) player.sendMessage("[scarlet]" + problem);

            viewing.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, ballot);
            return;
        }

        if(option == 3){
            //back to the running-vote list
            viewing.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, ballot);
            openVotes(player);
            return;
        }

        viewing.remove(player);
        top.colorgarden.ui.PanelManager.hide(player, ballot);
    }

    // ---------------------------------------------------------------- running votes

    /** Opens the list of running votes; the list is rebuilt on every click so settled ones vanish. */
    private static void openVotes(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        Seq<CampaignVote.Vote> running = CampaignVote.activeVotes();
        if(running.isEmpty()){
            top.colorgarden.ui.PanelManager.hide(player, main);
            player.sendMessage(I18n.get("campaign.vote.info-none"));
            return;
        }

        Seq<String[]> rows = new Seq<>();
        for(CampaignVote.Vote vote : running){
            rows.add(new String[]{I18n.get("campaign.menu.vote-entry", CampaignVote.describe(vote),
                vote.yes.size, vote.required(), vote.secondsLeft())});
        }
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.hide(player, main);
        top.colorgarden.ui.PanelManager.show(player, runningList, I18n.get("campaign.menu.vote-list-title"),
            I18n.get("campaign.menu.vote-list-hint"), rows.toArray(String[].class));
    }

    private static void onVotes(Player player, int option){
        if(option < 0) return;

        Seq<CampaignVote.Vote> running = CampaignVote.activeVotes();
        if(option >= running.size){
            top.colorgarden.ui.PanelManager.hide(player, runningList);
            if(option == running.size) openMain(player);
            return;
        }

        CampaignVote.Vote vote = running.get(option);

        //the list may be stale: the vote could have been settled or cancelled meanwhile
        if(!CampaignVote.activeVotes().contains(vote)){
            top.colorgarden.ui.PanelManager.hide(player, runningList);
            openVotes(player);
            player.sendMessage(I18n.get("campaign.vote.no-vote"));
            return;
        }

        top.colorgarden.ui.PanelManager.hide(player, runningList);
        pushVoteTo(player, vote);
    }
    private static void onSearch(Player player, String text){
        ListState state = listStates.get(player);
        if(state == null) return;

        showList(player, state.kind, text == null ? "" : text.trim(), 0, state.showAll);
    }

    /** Extracts the id from a "显示名 (id)" entry produced by {@link CampaignVote#search}. */
    private static String inside(String label){
        int open = label.lastIndexOf('(');
        int close = label.lastIndexOf(')');

        if(open < 0 || close <= open) return label;
        String inner = label.substring(open + 1, close).trim();

        //sector entries carry "planet:id"; the resolver accepts that form too
        return inner.isEmpty() ? label : inner;
    }

    /** Drops per-player state, e.g. when a player leaves. */
    public static void forget(@Nullable Player player){
        if(player == null) return;
        listStates.remove(player);
        pending.remove(player);
        treePickStates.remove(player);
        top.colorgarden.ui.PanelManager.forget(player);
    }

    // ---------------------------------------------------------------- wave skip count

    /** Presets offered above the free-form input. */
    private static final int[] waveSkipPresets = {1, 2, 3, 5, 10};

    /** Asks how many waves to skip before the confirmation step. */
    private static void openWaveSkip(Player player){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        top.colorgarden.ui.PanelManager.hide(player, main);
        top.colorgarden.ui.PanelManager.hide(player, waveSkip);

        Seq<String[]> rows = new Seq<>();
        for(int i = 0; i < waveSkipPresets.length; i += 2){
            String left = I18n.get("campaign.wave.skip-label", waveSkipPresets[i]);
            String right = i + 1 < waveSkipPresets.length
                ? I18n.get("campaign.wave.skip-label", waveSkipPresets[i + 1]) : "";
            rows.add(right.isEmpty() ? new String[]{left} : new String[]{left, right});
        }
        rows.add(new String[]{I18n.get("campaign.wave.skip-custom")});
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, waveSkip, I18n.get("campaign.wave.skipmenu-title"),
            I18n.get("campaign.wave.skipmenu-hint", mindustry.Vars.state.wave,
                Math.min(top.colorgarden.command.CampaignCommands.MAX_SKIP_WAVES,
                    top.colorgarden.command.CampaignCommands.remainingWaves())),
            rows.toArray(String[].class));
    }

    private static void onWaveSkip(Player player, int option){
        if(option < 0 || player == null || player.con == null) return;

        //one button per preset; padding to a full row shifted custom/back/close by one
        int slots = waveSkipPresets.length;
        if(option < slots){
            startWaveVote(player, waveSkipPresets[option]);
            return;
        }

        int rest = option - slots;
        if(rest == 0){
            top.colorgarden.ui.PanelManager.ask(player, waveSkipInput, I18n.get("campaign.wave.skip-input-title"),
                I18n.get("campaign.wave.skip-input-message",
                    Math.min(top.colorgarden.command.CampaignCommands.MAX_SKIP_WAVES,
                        top.colorgarden.command.CampaignCommands.remainingWaves())),
                3, "1", false);
        }else if(rest == 1){
            top.colorgarden.ui.PanelManager.hide(player, waveSkip);
            openMain(player);
        }else{
            top.colorgarden.ui.PanelManager.hide(player, waveSkip);
        }
    }

    /** Free-form entry: the dialog hands over whatever the player typed. */
    private static void onWaveSkipInput(Player player, String text){
        if(player == null || text == null || text.trim().isEmpty()) return;

        try{
            startWaveVote(player, Integer.parseInt(text.trim()));
        }catch(NumberFormatException e){
            player.sendMessage("[scarlet]" + I18n.get("campaign.wave.invalid-count", text.trim(),
                top.colorgarden.command.CampaignCommands.MAX_SKIP_WAVES));
            openWaveSkip(player);
        }
    }

    /** Confirms a wave vote carrying the chosen count. */
    private static void startWaveVote(Player player, int count){
        int waves = top.colorgarden.command.CampaignCommands.clampWaveCount(count);
        top.colorgarden.ui.PanelManager.hide(player, waveSkip);
        askConfirm(player, CampaignVote.Kind.wave, String.valueOf(waves),
            I18n.get("campaign.wave.skip-label", waves));
    }}
