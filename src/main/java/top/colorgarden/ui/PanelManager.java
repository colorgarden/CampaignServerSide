// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 colorgarden <colorgarden@outlook.com>

package top.colorgarden.ui;

import top.colorgarden.util.I18n;

import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Nullable;
import mindustry.gen.Call;
import mindustry.gen.Player;
import mindustry.ui.Menus;

/**
 * Owns every follow-up dialog the plugin pushes.
 *
 * <p>A server has no UI framework: {@code Menus#registerMenu} hands out an integer id once, and every
 * later {@code Call#followUpMenu} has to pass that same id back. Handing the ids out one by one in each
 * panel meant eleven fields per panel, a manual {@code init()} that had to run before anything opened, a
 * hand-written {@code hide} per id, and a per-player cleanup that was easy to forget — which is exactly
 * how a dialog once stayed on screen after its state was gone and every button silently did nothing.</p>
 *
 * <p>Here a panel is declared once as a {@link Panel}, gets its id on first use, and is opened, closed and
 * forgotten through the manager. Everything the old panels repeated is done in one place:</p>
 * <ul>
 *   <li>localisation: every callback runs inside {@code I18n.withLocale(localeOf(player))}</li>
 *   <li>the {@code option < 0} guard the vanilla client sends when the player presses back</li>
 *   <li>tracking what is open, so {@link #hideAll(Player)} closes exactly the dialogs that were opened</li>
 *   <li>dropping state on leave through {@link #forget(Player)}</li>
 * </ul>
 */
public final class PanelManager{
    /** Handles a click on a menu dialog. */
    public interface Chooser{
        void choose(Player player, int option);
    }

    /** Handles a submitted text input. */
    public interface Typer{
        void type(Player player, String text);
    }

    /** One dialog, identified by a stable key instead of an integer field. */
    public static final class Panel{
        public final String key;
        private final boolean text;
        private final @Nullable Chooser chooser;
        private final @Nullable Typer typer;
        private int id = -1;

        private Panel(String key, boolean text, @Nullable Chooser chooser, @Nullable Typer typer){
            this.key = key;
            this.text = text;
            this.chooser = chooser;
            this.typer = typer;
        }

        @Override
        public String toString(){
            return key;
        }
    }

    /** Panels in the order they were declared, so a failure can name the one that broke. */
    private static final Seq<Panel> panels = new Seq<>();
    /** What is currently on screen for each player. */
    private static final ObjectMap<Player, Seq<Panel>> open = new ObjectMap<>();
    /** Set once a registration has failed; menus never open again after that. */
    private static boolean broken;

    private PanelManager(){
    }

    // ---------------------------------------------------------------- registration

    /** Declares a menu dialog. Registration happens on first use, not at init time. */
    public static Panel menu(String key, Chooser onChoose){
        Panel panel = new Panel(key, false, onChoose, null);
        panels.add(panel);
        return panel;
    }

    /** Declares a text-input dialog. */
    public static Panel input(String key, Typer onType){
        Panel panel = new Panel(key, true, null, onType);
        panels.add(panel);
        return panel;
    }

    /** @return false once a dialog could not be registered, i.e. the host has no menu support. */
    public static boolean available(){
        return !broken;
    }

    /** Registers every declared panel now instead of on first use; used by the plugin's init. */
    public static boolean init(){
        for(Panel panel : panels){
            if(id(panel) < 0) return false;
        }
        return available();
    }

    /**
     * @return the stable id of this panel, registering it on first use, or -1 when the host refused.
     *
     * <p>Lazy registration removes the ordering requirement the old panels had: nothing has to happen
     * before the first dialog is opened.</p>
     */
    private static int id(Panel panel){
        if(panel.id >= 0) return panel.id;
        if(broken) return -1;

        try{
            //the manager owns the locale switch and the back guard, so no panel has to repeat them
            panel.id = panel.text
                ? Menus.registerTextInput((player, text) -> dispatchText(panel, player, text))
                : Menus.registerMenu((player, option) -> dispatchChoice(panel, player, option));
            return panel.id;
        }catch(Throwable t){
            broken = true;
            Log.warn("[CampaignServer] " + I18n.get("campaign.log.menu-unavailable", panel.key));
            return -1;
        }
    }

    private static void dispatchChoice(Panel panel, Player player, int option){
        if(panel.chooser == null) return;
        //the vanilla client sends -1 when the player closes the dialog with back/escape
        if(option < 0){
            track(player, panel, false);
            return;
        }

        I18n.withLocale(I18n.localeOf(player), () -> panel.chooser.choose(player, option));
    }

    private static void dispatchText(Panel panel, Player player, String text){
        if(panel.typer == null) return;
        track(player, panel, false);
        I18n.withLocale(I18n.localeOf(player), () -> panel.typer.type(player, text));
    }

    // ---------------------------------------------------------------- opening

    /** Pushes a menu dialog to one player. */
    public static void show(@Nullable Player player, Panel panel, String title, String message, String[][] rows){
        if(player == null || player.con == null) return;

        int id = id(panel);
        if(id < 0) return;

        track(player, panel, true);
        I18n.withLocale(I18n.localeOf(player),
            () -> Call.followUpMenu(player.con, id, title, message, rows));
    }

    /** Pushes a text-input dialog to one player. */
    public static void ask(@Nullable Player player, Panel panel, String title, String message,
                           int maxLength, String def, boolean numeric){
        if(player == null || player.con == null) return;

        int id = id(panel);
        if(id < 0) return;

        track(player, panel, true);
        I18n.withLocale(I18n.localeOf(player),
            () -> Call.textInput(player.con, id, title, message, maxLength, def, numeric));
    }

    // ---------------------------------------------------------------- closing

    /** Closes one dialog. Safe to call when it is not open. */
    public static void hide(@Nullable Player player, Panel panel){
        if(player == null || player.con == null) return;

        track(player, panel, false);
        int id = panel.id;
        if(id >= 0) Call.hideFollowUpMenu(player.con, id);
    }

    /**
     * Closes every dialog this manager opened for the player.
     *
     * <p>Navigating between own dialogs is done by opening the next one, but leaving a page that has no
     * successor (cancel, close, a finished action) has to take the whole stack down; forgetting one id is
     * what left players stuck in a dialog whose buttons no longer did anything.</p>
     */
    public static void hideAll(@Nullable Player player){
        if(player == null || player.con == null) return;

        Seq<Panel> shown = open.get(player);
        if(shown == null) return;

        //copy: the loop below mutates the tracker
        Seq<Panel> copy = new Seq<>(shown);
        for(Panel panel : copy){
            hide(player, panel);
        }
    }

    /** @return true when that dialog is currently open for the player. */
    public static boolean isOpen(@Nullable Player player, Panel panel){
        if(player == null) return false;
        Seq<Panel> shown = open.get(player);
        return shown != null && shown.contains(panel);
    }

    /** Drops every trace of the player; call on leave. */
    public static void forget(@Nullable Player player){
        if(player != null) open.remove(player);
    }

    /** @return how many dialogs are open for the player, for diagnostics. */
    public static int openCount(@Nullable Player player){
        Seq<Panel> shown = player == null ? null : open.get(player);
        return shown == null ? 0 : shown.size;
    }

    private static void track(Player player, Panel panel, boolean shown){
        if(player == null) return;

        Seq<Panel> list = open.get(player);
        if(shown){
            if(list == null){
                list = new Seq<>();
                open.put(player, list);
            }
            if(!list.contains(panel)) list.add(panel);
        }else if(list != null){
            list.remove(panel);
            if(list.isEmpty()) open.remove(player);
        }
    }
}
