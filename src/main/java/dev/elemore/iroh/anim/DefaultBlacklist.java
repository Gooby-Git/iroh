// SPDX-License-Identifier: MIT
// Copyright (c) maDU59_ and contributors (Fancy World Animations)
// Derived from FancyWorldAnimations (MIT), maDU59_: src/main/resources/assets/fwa/blacklist.json (branch 1.21.1, commit 04ee2fb3).
// Modified by Iroh contributors: the id lists re-typed as Java data; nothing else is taken from that file.
package dev.elemore.iroh.anim;

import java.util.Set;

/** FWA-1: mods and block ids that must never be animated by default (custom door machinery that FWA's authors found to break). */
final class DefaultBlacklist {
    private DefaultBlacklist() {}

    static final Set<String> MODS = Set.of("framedblocks", "copycats", "create_connected", "potioncauldron", "domum_ornamentum",
            "malisisdoorsreborn", "outpostzero");

    static final Set<String> BLOCKS = Set.of("create:train_door", "create:copper_door", "create:brass_door", "create:andesite_door",
            "create:framed_glass_door", "tfmg:aluminium_door", "tfmg:heavy_casing_door", "tfmg:heavy_plated_door", "tfmg:steel_door",
            "dawnoftimebuilder:spruce_paper_door", "dawnoftimebuilder:paper_door", "northstar:titanium_space_door",
            "northstar:iron_space_door");
}
