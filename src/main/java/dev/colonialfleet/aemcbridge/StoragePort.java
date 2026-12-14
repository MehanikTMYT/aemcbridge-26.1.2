/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation.
 */
package dev.colonialfleet.aemcbridge;

import appeng.api.stacks.AEItemKey;

/**
 * The bridge's entire view of AE2 network storage.
 * <p>
 * The bridge asks the grid's ordinary storage service for an exact
 * key and is told a number; it never asks <em>how</em> that key became reachable. Whether the stack
 * lives on a local drive, behind a P2P tunnel, or on the far side of a quantum link is invisible
 * here and must stay invisible -- see {@code auditTopologyNeutrality} in build.gradle, which fails
 * the build if this ever changes.
 * <p>
 * There is intentionally <em>no</em> {@code hasPermission} method. Authorization is not something
 * the bridge performs; it is something the network's own security-aware storage decorator performs
 * when {@link #extract} is called with the device's action source. A denial is simply a return value
 * of {@code 0}. The same holds for {@link #insert} and the device's INJECT permission.
 */
public interface StoragePort {

    /**
     * @return how many of {@code key} the network would hand over right now, without moving anything.
     *         A secured network that has not granted this device {@code EXTRACT} answers {@code 0}.
     */
    long simulateExtract(AEItemKey key, long amount);

    /**
     * Really removes up to {@code amount} of {@code key} from the network, carrying the device's own
     * identity.
     *
     * @return how many actually left the network.
     */
    long extract(AEItemKey key, long amount);

    /**
     * Offers up to {@code amount} of the exact {@code key} to the network as this device. Used only
     * for the confirmed undelivered remainder of a settled request.
     *
     * @return how many actually entered the network. A secured or full network answers fewer than
     *         {@code amount}; the remainder stays held for retry or manual collection.
     */
    long insert(AEItemKey key, long amount);

    /**
     * A read-only craftability query, used purely to distinguish {@link SupplyStatus#NOT_STORED} from
     * {@link SupplyStatus#CRAFTABLE_BUT_AUTOCRAFT_DISABLED} in the status report.
     * <p>
     * Round 19 never acts on the answer: no crafting job is ever planned or submitted.
     */
    boolean isCraftable(AEItemKey key);

    /**
     * Defense-in-depth <em>status probe only</em>.
     * <p>
     * This exists so that a denied operation can be <em>reported</em> as a security denial rather
     * than being mislabelled "not stored" -- a secured network refuses simulation and modulation
     * alike, so the two are otherwise indistinguishable from the outside.
     * <p>
     * It is emphatically <strong>not</strong> an authorization gate. Nothing in this mod branches on
     * it to decide whether an extraction may proceed; the only thing that decides that is the
     * network's own security-aware storage returning a number. Duplicating the authorization
     * decision here would create a second, divergent policy, which is exactly what must not happen.
     *
     * @return the network's own answer to "would this device be allowed to extract", for messaging.
     */
    boolean extractPermittedForStatusReport();
}
