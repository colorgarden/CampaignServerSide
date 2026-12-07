// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 colorgarden <colorgarden@outlook.com>

package top.colorgarden.ui;

import top.colorgarden.util.I18n;

/**
 * The campaign operations, declared once and rendered by both panels.
 *
 * <p>An operator panel and a vote panel are the same set of operations reached two ways: an operator
 * applies one directly, everyone else has to win a vote for it. The panels used to keep their own
 * ordered button table and their own {@code switch(option)}, which meant two hand-maintained copies of
 * "which index is which operation" — and the bugs that come with it (a padded row width, a close button
 * hardcoded to {@code 9}, an action silently falling through to {@code default}).</p>
 *
 * <p>Here the layout is a table: bundle keys for the labels, one {@link Do} per cell, same row breaks as
 * before. Both panels ask the same table for its labels and for what a clicked index means, so the two
 * copies cannot drift apart while every label, order and row break stays exactly what it was.</p>
 */
public final class CampaignActions{
    /** One entry point, independent of who triggers it. */
    public enum Do{
        sector, research, planet, destination, redirect, pause, wave, abandon,
        /** Vote panel: the list of running votes. */
        info,
        /** Operator panel: the wave-skip picker. */
        skip,
        /** Operator panel: the vote settings. */
        settings,
        difficulty, rules, close
    }

    /** A rendered layout plus the mapping from flattened index back to {@link Do}. */
    public static final class Plan{
        private final Do[][] grid;
        private final String[][] keys;

        private Plan(Do[][] grid, String[][] keys){
            this.grid = grid;
            this.keys = keys;
        }

        /** @return the labels in the same shape the client is shown. */
        public String[][] labels(){
            String[][] out = new String[keys.length][];
            for(int row = 0; row < keys.length; row++){
                out[row] = new String[keys[row].length];
                for(int col = 0; col < keys[row].length; col++){
                    out[row][col] = I18n.get(keys[row][col]);
                }
            }
            return out;
        }

        /** @return what a flattened option index means, or null when it is out of range. */
        public Do at(int option){
            if(option < 0) return null;
            int index = 0;
            for(Do[] row : grid){
                for(Do action : row){
                    if(index++ == option) return action;
                }
            }
            return null;
        }

        /** @return the index of the close button, which is always the last cell. */
        public int close(){
            return count() - 1;
        }

        /** @return how many buttons this layout flattens to. */
        public int count(){
            int total = 0;
            for(Do[] row : grid) total += row.length;
            return total;
        }
    }

    /** The vote panel: everything a player may propose, plus the running-vote list. */
    private static final Plan vote = new Plan(
        new Do[][]{
            {Do.sector, Do.research},
            {Do.planet, Do.destination},
            {Do.redirect, Do.pause},
            {Do.wave, Do.abandon},
            {Do.info},
            {Do.close}
        },
        new String[][]{
            {"campaign.menu.sector", "campaign.menu.research"},
            {"campaign.menu.planet", "campaign.menu.destination"},
            {"campaign.menu.redirect", "campaign.menu.pause"},
            {"campaign.menu.wave", "campaign.menu.abandon"},
            {"campaign.menu.info"},
            {"campaign.menu.close"}
        });

    /**
     * The operator panel: the same operations applied directly, plus the tools that have no vote at all
     * (wave skip, vote settings, difficulty, rules).
     */
    private static final Plan admin = new Plan(
        new Do[][]{
            {Do.research, Do.sector},
            {Do.planet, Do.destination},
            {Do.redirect, Do.pause},
            {Do.skip, Do.settings},
            {Do.difficulty, Do.rules, Do.abandon},
            {Do.close}
        },
        new String[][]{
            {"campaign.admin.research", "campaign.admin.sector"},
            {"campaign.admin.planet", "campaign.menu.destination"},
            {"campaign.menu.redirect", "campaign.admin.pause"},
            {"campaign.admin.skipwave", "campaign.admin.vote"},
            {"campaign.admin.difficulty", "campaign.admin.rules", "campaign.admin.abandon"},
            {"campaign.menu.close"}
        });

    private CampaignActions(){
    }

    /** @return the layout the vote panel shows. */
    public static Plan vote(){
        return vote;
    }

    /** @return the layout the operator panel shows. */
    public static Plan admin(){
        return admin;
    }
}
