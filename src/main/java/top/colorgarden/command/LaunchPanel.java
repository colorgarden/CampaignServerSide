// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 colorgarden <colorgarden@outlook.com>

package top.colorgarden.command;

import top.colorgarden.core.CoreBlueprints;
import top.colorgarden.core.LaunchCargo;
import top.colorgarden.core.SectorService;
import top.colorgarden.util.I18n;

import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Nullable;
import mindustry.Vars;
import mindustry.gen.Call;
import mindustry.gen.Player;
import mindustry.type.Item;
import mindustry.type.Sector;
import mindustry.ui.Menus;

/**
 * The launch setup dialog: shown before a sector is created for the first time.
 *
 * <p>Vanilla asks the launching player for a core loadout and the item cargo in
 * {@code LaunchLoadoutDialog}. A dedicated server has no {@code Control}, so the plugin asks here: the
 * blueprint list works like the vanilla loadout picker (a single-core blueprint is the "core type"
 * choice), and the cargo page replaces the item grid with -/+ buttons per item.</p>
 */
public class LaunchPanel{
    private static final int PER_PAGE = 24;

    private static final top.colorgarden.ui.PanelManager.Panel main = top.colorgarden.ui.PanelManager.menu("launch.main", LaunchPanel::onMain);
    private static final top.colorgarden.ui.PanelManager.Panel list = top.colorgarden.ui.PanelManager.menu("launch.list", LaunchPanel::onList);
    private static final top.colorgarden.ui.PanelManager.Panel cargo = top.colorgarden.ui.PanelManager.menu("launch.cargo", LaunchPanel::onCargo);
    private static final top.colorgarden.ui.PanelManager.Panel upload = top.colorgarden.ui.PanelManager.input("launch.upload", LaunchPanel::onUpload);
    private static final top.colorgarden.ui.PanelManager.Panel manage = top.colorgarden.ui.PanelManager.menu("launch.manage", LaunchPanel::onManage);
    private static final top.colorgarden.ui.PanelManager.Panel action = top.colorgarden.ui.PanelManager.menu("launch.action", LaunchPanel::onAction);
    private static final top.colorgarden.ui.PanelManager.Panel confirm = top.colorgarden.ui.PanelManager.menu("launch.confirm", LaunchPanel::onConfirm);
    private static final top.colorgarden.ui.PanelManager.Panel rename = top.colorgarden.ui.PanelManager.input("launch.rename", LaunchPanel::onRename);
    /** Which optional actions the main page laid out, in the order the client shows them. */
    private static final ObjectMap<Player, Seq<String>> mainActions = new ObjectMap<>();

    private static final ObjectMap<Player, SectorService.PendingLaunch> pending = new ObjectMap<>();
    /** Set when the dialog was opened to prepare a vote instead of an immediate launch. */
    private static final ObjectMap<Player, Runnable> voteAction = new ObjectMap<>();
    private static final ObjectMap<Player, Integer> listPage = new ObjectMap<>();
    private static final ObjectMap<Player, Integer> cargoPage = new ObjectMap<>();
    private static final ObjectMap<Player, Integer> managePage = new ObjectMap<>();
    /** The uploaded blueprint the manage pages act on. */
    private static final ObjectMap<Player, CoreBlueprints.Entry> manageTarget = new ObjectMap<>();

    public static void show(Player player, SectorService.PendingLaunch launch){
        Log.info("[CampaignServer] launch dialog: player=@ available=@ con=@ sector=@", player == null ? "-" : player.plainName(), top.colorgarden.ui.PanelManager.available(), player != null && player.con != null, launch == null ? "-" : launch.sector.name());

        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null){
            Log.warn("[CampaignServer] launch dialog skipped, generating immediately.");
            SectorService.enterNow(launch);
            return;
        }

        pending.put(player, launch);
        listPage.put(player, 0);
        cargoPage.put(player, 0);
        //the dialog is built in the player's own language, not the server default
        I18n.withLocale(I18n.localeOf(player), () -> openMain(player));
    }

    /**
     * Opens the setup dialog before a vote is started, so the city is configured up front instead of
     * after the vote already passed.
     */
    public static void showForVote(Player player, SectorService.PendingLaunch launch, Runnable onConfirm){
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null){
            onConfirm.run();
            return;
        }

        pending.put(player, launch);
        voteAction.put(player, onConfirm);
        listPage.put(player, 0);
        cargoPage.put(player, 0);
        I18n.withLocale(I18n.localeOf(player), () -> openMain(player));
    }

    /** @return true while this player has an open launch setup dialog. */
    public static boolean isWaiting(@Nullable Player player){
        return player != null && pending.containsKey(player);
    }

    public static void forget(@Nullable Player player){
        if(player == null) return;
        pending.remove(player);
        listPage.remove(player);
        cargoPage.remove(player);
    }

    private static void hideAll(Player player){
        top.colorgarden.ui.PanelManager.hideAll(player);
    }

    // ---------------------------------------------------------------- main page

    private static void openMain(Player player){
        hideAll(player);
        SectorService.PendingLaunch launch = pending.get(player);
        if(launch == null) return;

        //vanilla only offers a launch loadout where the planet allows it (Erekir does not), so the
        //blueprint and cargo lines would describe something that is never applied there
        boolean loadout = launch.sector.allowLaunchSchematics();
        boolean cargo = launch.sector.allowLaunchLoadout();

        StringBuilder message = new StringBuilder(I18n.get("campaign.launch.message", launch.sector.name()));
        if(loadout){
            message.append('\n').append(CoreBlueprints.describe());
        }else{
            message.append('\n').append(I18n.get("campaign.core.planet-disallows",
                launch.sector.planet.localizedName));
        }
        if(cargo){
            message.append('\n').append(I18n.get("campaign.launch.cargo", "\n" + LaunchCargo.describeGrid()));
        }

        //Menus only skips null entries, an empty string still renders a blank button and consumes an
        //index. The rows are therefore built from the enabled actions, and the handler walks a flattened
        //copy of those same rows, so the offsets can never drift from what the client shows.
        Seq<String> actions = new Seq<>();
        if(loadout) actions.add("blueprint");
        if(cargo) actions.add("cargo");

        Seq<String> firstRow = new Seq<>();
        for(String action : actions){
            firstRow.add(action.equals("blueprint")
                ? I18n.get("campaign.launch.blueprints")
                : I18n.get("campaign.launch.cargo-edit"));
        }

        String[][] options = firstRow.isEmpty()
            ? new String[][]{{I18n.get("campaign.launch.confirm"), I18n.get("campaign.launch.cancel")}}
            : new String[][]{firstRow.toArray(String.class),
                {I18n.get("campaign.launch.confirm"), I18n.get("campaign.launch.cancel")}};

        mainActions.put(player, actions);
        top.colorgarden.ui.PanelManager.show(player, main, I18n.get("campaign.launch.title"), message.toString(), options);
    }

    private static void onMain(Player player, int option){
        if(option < 0) return;

        //the indices follow the rows that were actually sent, not a recomputed guess
        Seq<String> actions = mainActions.get(player);
        if(actions == null) actions = new Seq<>();

        int confirm = actions.size;

        if(option < actions.size){
            if(actions.get(option).equals("blueprint")) openList(player, 0);
            else openCargo(player, 0);
        }else if(option == confirm){
            SectorService.PendingLaunch launch = pending.remove(player);
            Runnable action = voteAction.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, main);

            if(action != null){
                action.run();
            }else if(launch != null){
                SectorService.enterNow(launch);
            }
        }else{
            pending.remove(player);
            voteAction.remove(player);
            top.colorgarden.ui.PanelManager.hide(player, main);
            player.sendMessage(I18n.get("campaign.launch.cancelled"));
        }
    }

    // ---------------------------------------------------------------- blueprint list

    private static void openList(Player player, int page){
        hideAll(player);
        Seq<CoreBlueprints.Entry> entries = CoreBlueprints.entries();
        int pages = Math.max(1, (entries.size + PER_PAGE - 1) / PER_PAGE);
        int current = Math.max(0, Math.min(pages - 1, page));
        listPage.put(player, current);

        Seq<String[]> rows = new Seq<>();
        for(int i = current * PER_PAGE; i < Math.min(entries.size, (current + 1) * PER_PAGE); i++){
            CoreBlueprints.Entry entry = entries.get(i);
            String mark = entry == CoreBlueprints.selectedEntry() ? " [green]>[]" : "";
            //a blueprint naming content that is not unlocked cannot be launched; say which blocks
            String locked = entry.usable() ? ""
                : " [scarlet]— " + I18n.get("campaign.core.blueprint-locked", entry.lockedNames()) + "[]";
            rows.add(new String[]{entry.name + mark + locked});
        }

        rows.add(new String[]{I18n.get("campaign.launch.upload"), I18n.get("campaign.core.manage"),
            I18n.get("campaign.launch.back")});
        rows.add(new String[]{I18n.get("campaign.menu.prev"), I18n.get("campaign.menu.next"),
            I18n.get("campaign.menu.close")});

        String message = I18n.get("campaign.launch.blueprint-hint", current + 1, pages);

        top.colorgarden.ui.PanelManager.show(player, list, I18n.get("campaign.launch.blueprints"), message, rows.toArray(String[].class));
    }

    private static void onList(Player player, int option){
        if(option < 0) return;

        Seq<CoreBlueprints.Entry> entries = CoreBlueprints.entries();
        int page = listPage.get(player, 0);
        int from = page * PER_PAGE;
        //when the list shrank while a player sat on a later page, the plain subtraction went negative and
        //every row button fell through to the "else" branch
        int visible = Math.max(0, Math.min(entries.size, from + PER_PAGE) - from);

        if(option < visible){
            CoreBlueprints.Entry entry = entries.get(from + option);
            if(!entry.usable()){
                player.sendMessage("[scarlet]" + I18n.get("campaign.core.blueprint-locked", entry.lockedNames()));
                return;
            }
            CoreBlueprints.select(entry.name);
            top.colorgarden.ui.PanelManager.hide(player, list);
            openMain(player);
            return;
        }

        int rest = option - visible;
        switch(rest){
            case 0 -> top.colorgarden.ui.PanelManager.ask(player, upload, I18n.get("campaign.launch.upload"),
                I18n.get("campaign.admin.core-hint"), 20000, "", false);
            case 1 -> openManage(player, 0);
            case 2 -> {
                top.colorgarden.ui.PanelManager.hide(player, list);
                openMain(player);
            }
            case 3 -> openList(player, page - 1);
            case 4 -> openList(player, page + 1);
            default -> top.colorgarden.ui.PanelManager.hide(player, list);
        }
    }

    // ---------------------------------------------------------------- rename / delete

    /** Lists the uploaded blueprints, which are the only ones that can be renamed or deleted. */
    private static void openManage(Player player, int page){
        hideAll(player);
        if(!top.colorgarden.ui.PanelManager.available() || player == null || player.con == null) return;

        Seq<CoreBlueprints.Entry> custom = new Seq<>();
        for(CoreBlueprints.Entry entry : CoreBlueprints.entries()){
            if(entry.editable()) custom.add(entry);
        }

        int pages = Math.max(1, (custom.size + PER_PAGE - 1) / PER_PAGE);
        int current = Math.max(0, Math.min(pages - 1, page));
        managePage.put(player, current);

        Seq<String[]> rows = new Seq<>();
        if(custom.isEmpty()){
            rows.add(new String[]{I18n.get("campaign.admin.empty")});
        }else{
            for(int i = current * PER_PAGE; i < Math.min(custom.size, (current + 1) * PER_PAGE); i++){
                rows.add(new String[]{custom.get(i).name});
            }
        }
        rows.add(new String[]{I18n.get("campaign.menu.prev"), I18n.get("campaign.menu.next")});
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, manage, I18n.get("campaign.core.manage"),
            I18n.get("campaign.core.manage-hint"), rows.toArray(String[].class));
    }

    private static void onManage(Player player, int option){
        if(option < 0) return;

        Seq<CoreBlueprints.Entry> custom = new Seq<>();
        for(CoreBlueprints.Entry entry : CoreBlueprints.entries()){
            if(entry.editable()) custom.add(entry);
        }

        int page = managePage.get(player, 0);
        int from = page * PER_PAGE;
        int visible = Math.max(0, Math.min(custom.size, from + PER_PAGE) - from);

        if(option < visible){
            manageTarget.put(player, custom.get(from + option));
            openAction(player);
            return;
        }

        int rest = option - visible;
        switch(rest){
            case 0 -> openManage(player, page - 1);
            case 1 -> openManage(player, page + 1);
            case 2 -> {
                top.colorgarden.ui.PanelManager.hide(player, manage);
                openList(player, 0);
            }
            default -> top.colorgarden.ui.PanelManager.hide(player, manage);
        }
    }

    private static void openAction(Player player){
        hideAll(player);
        CoreBlueprints.Entry entry = manageTarget.get(player);
        if(entry == null) return;

        Seq<String[]> rows = new Seq<>();
        if(entry.editable()){
            rows.add(new String[]{I18n.get("campaign.core.rename"), I18n.get("campaign.core.delete")});
        }else{
            //generated presets are fixed; the buttons stay visible but say why they do nothing
            rows.add(new String[]{I18n.get("campaign.core.not-editable")});
        }
        rows.add(new String[]{I18n.get("campaign.menu.back"), I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, action, entry.describe(), "", rows.toArray(String[].class));
    }

    private static void onAction(Player player, int option){
        if(option < 0) return;

        CoreBlueprints.Entry entry = manageTarget.get(player);
        if(entry == null){
            //the target was cleared by an earlier rename/remove, but the dialog is still on screen.
            //Falling through to the row handling below keeps its back/close buttons working instead of
            //returning silently and sealing the player inside a dialog that cannot be dismissed.
            hideAll(player);
            openManage(player, managePage.get(player, 0));
            return;
        }

        if(!entry.editable()){
            if(option == 1){
                openManage(player, managePage.get(player, 0));
            }else if(option >= 2){
                top.colorgarden.ui.PanelManager.hide(player, action);
            }
            return;
        }

        switch(option){
            case 0 -> top.colorgarden.ui.PanelManager.ask(player, rename, I18n.get("campaign.core.rename"),
                I18n.get("campaign.core.rename-hint"), 64, entry.name, false);
            case 1 -> openConfirm(player);
            case 2 -> openManage(player, managePage.get(player, 0));
            default -> top.colorgarden.ui.PanelManager.hide(player, action);
        }
    }

    private static void openConfirm(Player player){
        CoreBlueprints.Entry entry = manageTarget.get(player);
        if(entry == null) return;

        String[][] rows = {
            {I18n.get("campaign.core.delete"), I18n.get("campaign.menu.cancel")}
        };

        top.colorgarden.ui.PanelManager.show(player, confirm, I18n.get("campaign.core.delete"),
            I18n.get("campaign.core.delete-confirm", entry.name), rows);
    }

    private static void onConfirm(Player player, int option){
        if(option < 0) return;

        CoreBlueprints.Entry entry = manageTarget.get(player);
        top.colorgarden.ui.PanelManager.hide(player, confirm);

        if(entry == null) return;

        if(option != 0){
            openAction(player);
            return;
        }

        boolean removed = CoreBlueprints.remove(entry);
        player.sendMessage(I18n.get(removed ? "campaign.core.removed" : "campaign.core.remove-failed",
            entry.name, ""));
        manageTarget.remove(player);
        openManage(player, managePage.get(player, 0));
    }

    private static void onRename(Player player, String text){
        CoreBlueprints.Entry entry = manageTarget.get(player);
        top.colorgarden.ui.PanelManager.hide(player, rename);

        if(entry == null) return;

        if(text == null || text.trim().isEmpty()){
            player.sendMessage("[scarlet]" + I18n.get("campaign.core.rename-failed", ""));
            openAction(player);
            return;
        }

        boolean renamed = CoreBlueprints.rename(entry, text);
        player.sendMessage(renamed
            ? I18n.get("campaign.core.renamed", text.trim())
            : I18n.get("campaign.core.rename-failed", entry.name));
        manageTarget.remove(player);
        openManage(player, managePage.get(player, 0));
    }

    private static void onUpload(Player player, String text){
        String problem = CoreBlueprints.check(text);
        if(problem != null){
            player.sendMessage("[scarlet]" + problem);
            return;
        }

        String name = CoreBlueprints.add(text);
        if(name != null) CoreBlueprints.select(name);
        player.sendMessage(I18n.get("campaign.core.saved-message", CoreBlueprints.describe()));
        openList(player, Math.max(0, CoreBlueprints.entries().size / PER_PAGE));
    }

    // ---------------------------------------------------------------- cargo

    private static Seq<Item> cargoItems(){
        Seq<Item> out = new Seq<>();
        for(Item item : Vars.content.items()){
            if(item.unlocked()) out.add(item);
        }
        return out;
    }

    private static void openCargo(Player player, int page){
        hideAll(player);
        Seq<Item> items = cargoItems();
        int pages = Math.max(1, (items.size + PER_PAGE - 1) / PER_PAGE);
        int current = Math.max(0, Math.min(pages - 1, page));
        cargoPage.put(player, current);

        top.colorgarden.ui.PanelManager.hide(player, main);

        Seq<String[]> rows = new Seq<>();
        for(int i = current * PER_PAGE; i < Math.min(items.size, (current + 1) * PER_PAGE); i++){
            Item item = items.get(i);
            int amount = LaunchCargo.amount(item);
            rows.add(new String[]{item.localizedName + ": " + amount, "-50", "+50", I18n.get("campaign.launch.max")});
        }

        rows.add(new String[]{I18n.get("campaign.launch.max-all"), I18n.get("campaign.launch.clear-cargo"), I18n.get("campaign.launch.back")});
        rows.add(new String[]{I18n.get("campaign.menu.prev"), I18n.get("campaign.menu.next"),
            I18n.get("campaign.menu.close")});

        top.colorgarden.ui.PanelManager.show(player, cargo, I18n.get("campaign.launch.cargo-title"),
            I18n.get("campaign.launch.cargo-hint", current + 1, pages, LaunchCargo.capacity()), rows.toArray(String[].class));
    }

    private static void onCargo(Player player, int option){
        if(option < 0) return;

        Seq<Item> items = cargoItems();
        int page = cargoPage.get(player, 0);
        int from = page * PER_PAGE;
        int visible = Math.max(0, Math.min(items.size, from + PER_PAGE) - from);

        if(option < visible * 4){
            Item item = items.get(from + option / 4);
            int cell = option % 4;

            if(cell == 1) LaunchCargo.addAmount(item, -50);
            if(cell == 2) LaunchCargo.addAmount(item, 50);
            if(cell == 3) LaunchCargo.addAmount(item, LaunchCargo.capacity() - LaunchCargo.amount(item));

            openCargo(player, page);
            return;
        }

        int rest = option - visible * 4;
        switch(rest){
            case 0 -> {
                LaunchCargo.maxAll();
                openCargo(player, page);
            }
            case 1 -> {
                LaunchCargo.set("");
                openCargo(player, page);
            }
            case 2 -> {
                top.colorgarden.ui.PanelManager.hide(player, cargo);
                openMain(player);
            }
            case 3 -> openCargo(player, page - 1);
            case 4 -> openCargo(player, page + 1);
            default -> top.colorgarden.ui.PanelManager.hide(player, cargo);
        }
    }
}