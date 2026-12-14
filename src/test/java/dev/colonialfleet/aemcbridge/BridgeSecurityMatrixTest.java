package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import appeng.api.config.Actionable;
import appeng.me.security.SecurityAwareMEStorage;
import appeng.me.security.SecurityDomain;
import appeng.me.security.SecurityDomainRegistry;
import appeng.me.security.SecurityService;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.security.IDeviceIdentity;
import appeng.api.networking.security.PrincipalId;
import appeng.api.networking.security.SecurityDomainState;
import appeng.api.networking.security.SecurityPermissions;
import appeng.api.networking.storage.IStorageService;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;

import com.minecolonies.api.colony.requestsystem.request.RequestState;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.entity.player.Player;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

/**
 * Phase E2 -- the security integration matrix.
 *
 * <h2>Everything under test here is production AE2 code</h2>
 * The matrix drives the <em>real</em> {@link SecurityService} against a <em>real</em>
 * {@link SecurityDomainRegistry} and a <em>real</em> {@link SecurityAwareMEStorage}. There is no mock
 * permission checker anywhere in this file -- a mock would only prove that the mock agrees with
 * itself. The ACL, the principal resolution and the storage decorator are all the shipped
 * implementations.
 * <p>
 * The service exposes a package-private test seam for supplying an in-memory registry instead of a
 * server-backed one. Placing this test in {@code appeng.me.security} to reach it would split that
 * package across two modules and the modular test runtime rejects that, so the seam is invoked
 * reflectively instead. That affects only <em>how the registry is handed over</em>; every permission
 * decision below is still made by AE2's own code.
 *
 * <h2>What is actually being proved</h2>
 * That the bridge's denial is enforced <em>inside AE2's storage boundary</em>. Every assertion below
 * reads the number returned by {@code SecurityAwareMEStorage.extract}, which is the same call the
 * bridge's {@code GridStoragePort} makes. No test asks the bridge whether it thinks it is allowed.
 */
@BootstrapMinecraft
class BridgeSecurityMatrixTest {


    private AEItemKey COBBLE;
    private CountingStorage backing;
    private SecurityService security;
    private SecurityDomainRegistry registry;
    private SecurityDomain domain;
    private SecurityAwareMEStorage secured;

    private UUID ownerId;
    private UUID otherPlayerId;
    private FakeDevice bridgeDevice;
    private FakeDevice otherDevice;
    private FakeDevice anonymousMachine;

    @BeforeEach
    void setUp() {
        COBBLE = AEItemKey.of(Items.COBBLESTONE);
        backing = new CountingStorage(1000);
        ownerId = UUID.randomUUID();
        otherPlayerId = UUID.randomUUID();
        bridgeDevice = new FakeDevice(UUID.randomUUID());
        otherDevice = new FakeDevice(UUID.randomUUID());
        anonymousMachine = new FakeDevice(null);
    }

    /** Puts the grid into LEGACY (no domain ever bound) -- vanilla AE2 semantics. */
    private void makeLegacyNetwork() {
        security = new SecurityService(fakeGrid(List.of(fakeNode())));
        registry = SecurityDomainRegistry.createForTesting();
        installRegistry(security, registry);
        installDeviceRegistry(security, deviceRegistry);
        secured = new SecurityAwareMEStorage(backing, security);
    }

    /** Puts the grid into SECURED with a fresh, empty-ACL domain owned by {@link #ownerId}. */
    private void makeSecuredNetwork() {
        security = new SecurityService(fakeGrid(List.of(fakeNode())));
        registry = SecurityDomainRegistry.createForTesting();
        installRegistry(security, registry);
        installDeviceRegistry(security, deviceRegistry);
        var domainId = security.bootstrapDomain(ownerId);
        domain = registry.getDomain(domainId);
        secured = new SecurityAwareMEStorage(backing, security);
    }

    private IActionSource deviceSource(FakeDevice device) {
        // Round 32: routed through the registry-backed shape; see registeredDeviceSource.
        return device.deviceId == null ? IActionSource.ofMachine(device)
                : registeredDeviceSource(device.deviceId);
    }

    // ---------------------------------------------------------------- A

    @Test
    @DisplayName("E2.A LEGACY network + bridge device -> extraction succeeds")
    void legacyNetworkAllowsDevice() {
        makeLegacyNetwork();
        assertEquals(SecurityDomainState.LEGACY, security.getState());
        long moved = secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice));
        assertEquals(64, moved);
        assertEquals(64, backing.extractedTotal, "the extraction reached the real storage");
    }

    // ---------------------------------------------------------------- B

    @Test
    @DisplayName("E2.B SECURED + no device grant -> denied, 0 items move")
    void securedWithoutGrantDenies() {
        makeSecuredNetwork();
        assertEquals(SecurityDomainState.SECURED, security.getState());
        long moved = secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice));
        assertEquals(0, moved);
        assertEquals(0, backing.extractedTotal, "the underlying storage was never reached");
        assertEquals(0, backing.extractCalls, "the decorator refused before delegating");
    }

    @Test
    @DisplayName("E2.B a denied SIMULATE also yields 0, so the bridge never over-promises")
    void securedWithoutGrantDeniesSimulation() {
        makeSecuredNetwork();
        assertEquals(0, secured.extract(COBBLE, 64, Actionable.SIMULATE, deviceSource(bridgeDevice)));
    }

    // ---------------------------------------------------------------- C

    @Test
    @DisplayName("E2.C SECURED + device EXTRACT grant -> extraction succeeds")
    void securedWithDeviceGrantSucceeds() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(bridgeDevice.deviceId), EnumSet.of(SecurityPermissions.EXTRACT));
        long moved = secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice));
        assertEquals(64, moved);
        assertEquals(64, backing.extractedTotal);
    }

    // ---------------------------------------------------------------- D

    @Test
    @DisplayName("E2.D SECURED + device granted only CRAFT -> extraction denied")
    void craftGrantDoesNotImplyExtract() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(bridgeDevice.deviceId), EnumSet.of(SecurityPermissions.CRAFT));
        assertEquals(0, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice)));
        assertEquals(0, backing.extractedTotal);
    }

    @Test
    @DisplayName("A secured return needs INJECT for this device; EXTRACT still permits supply")
    void returnUsesTheDevicesInjectGrant() {
        makeSecuredNetwork();
        var principal = PrincipalId.ofDevice(bridgeDevice.deviceId);
        domain.grant(principal, EnumSet.of(SecurityPermissions.EXTRACT));
        domain.grant(PrincipalId.ofDevice(otherDevice.deviceId), EnumSet.of(SecurityPermissions.INJECT));
        assertTrue(security.hasPermission(IActionSource.ofPlayer(fakePlayer(ownerId)), SecurityPermissions.INJECT));

        var storageService = org.mockito.Mockito.mock(IStorageService.class);
        org.mockito.Mockito.when(storageService.getInventory()).thenReturn(secured);
        var grid = org.mockito.Mockito.mock(IGrid.class);
        org.mockito.Mockito.when(grid.getStorageService()).thenReturn(storageService);
        var storage = new GridStoragePort(grid, deviceSource(bridgeDevice));

        var journal = new BridgeJournal();
        var colony = new FakeColonyView(21);
        var cursor = new RequestDiscoveryService.Cursor();
        var warehouse = new FakePorts.Warehouse(64);
        warehouse.realInsertOverride = 0L;
        var token = colony.addExactRequest(new ItemStack(Items.COBBLESTONE), 8);

        BridgeLifecycleService.step(journal, colony, storage, warehouse, cursor);
        assertEquals(8, journal.held());
        assertEquals(992, backing.amount);

        colony.transition(token, RequestState.CANCELLED);
        assertEquals(SupplyStatus.ESCROW_ORPHANED,
                BridgeLifecycleService.step(journal, colony, storage, warehouse, cursor).status());
        assertEquals(8, journal.held());
        assertEquals(992, backing.amount, "the device borrowed another principal's grant");

        domain.grant(principal, EnumSet.of(SecurityPermissions.INJECT));
        assertEquals(SupplyStatus.RECONCILED,
                BridgeLifecycleService.step(journal, colony, storage, warehouse, cursor).status());
        assertTrue(journal.isIdle());
        assertEquals(1000, backing.amount);
        assertEquals(0, warehouse.insertedTotal);
    }

    // ---------------------------------------------------------------- E

    @Test
    @DisplayName("E2.E SECURED + player has EXTRACT but the device does not -> denied")
    void playerGrantDoesNotLeakToDevice() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofPlayer(otherPlayerId), EnumSet.of(SecurityPermissions.EXTRACT));
        // The device's own principal is untouched, so its action is still refused.
        assertEquals(0, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice)));
        assertEquals(0, backing.extractedTotal);
    }

    // ---------------------------------------------------------------- F

    @Test
    @DisplayName("E2.F SECURED + a DIFFERENT device has EXTRACT -> this device is still denied")
    void otherDeviceGrantDoesNotLeak() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(otherDevice.deviceId), EnumSet.of(SecurityPermissions.EXTRACT));
        assertEquals(0, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice)));
        // and the granted device really can, so the grant itself was effective
        assertEquals(64, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(otherDevice)));
    }

    // ---------------------------------------------------------------- G

    @Test
    @DisplayName("E2.G the owner triggering an ungranted device does NOT turn it into a player action")
    void ownerTriggeringDeviceDoesNotEscalate() {
        makeSecuredNetwork();
        // The domain owner implicitly holds every permission...
        assertTrue(security.hasPermission(IActionSource.ofPlayer(fakePlayer(ownerId)),
                SecurityPermissions.EXTRACT));
        // ...but the bridge's own action source names only the device, so the owner's authority is
        // not borrowed. This is the property ColonyLink's ofPlayer(player, part) design cannot have.
        assertEquals(0, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice)));
        assertEquals(0, backing.extractedTotal);
    }

    @Test
    @DisplayName("the resolver short-circuits on player: a player-bearing source IGNORES the machine")
    void aPlayerBearingSourceWouldBypassTheDeviceAcl() {
        makeSecuredNetwork();
        // Documented here as the exact anti-pattern the bridge avoids: had GridStoragePort used
        // ofPlayer(owner, device), the owner's implicit permissions would have carried the day and
        // the device's (absent) grant would never have been consulted.
        long moved = secured.extract(COBBLE, 64, Actionable.MODULATE,
                IActionSource.ofPlayer(fakePlayer(ownerId), bridgeDevice));
        assertEquals(64, moved, "player identity wins -- which is why the bridge never passes one");
    }

    // ---------------------------------------------------------------- H

    @Test
    @DisplayName("E2.H a machine with no IDeviceIdentity gets only what EVERYONE has")
    void unidentifiedMachineFallsBackToEveryone() {
        makeSecuredNetwork();
        assertEquals(0, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(anonymousMachine)));
        domain.grant(PrincipalId.EVERYONE, EnumSet.of(SecurityPermissions.EXTRACT));
        assertEquals(64, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(anonymousMachine)));
    }

    @Test
    @DisplayName("E2.H revoking the grant re-denies immediately -- no cached decision")
    void revocationTakesEffectAtOnce() {
        makeSecuredNetwork();
        var principal = PrincipalId.ofDevice(bridgeDevice.deviceId);
        domain.grant(principal, EnumSet.of(SecurityPermissions.EXTRACT));
        assertEquals(64, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice)));
        domain.revokeAll(principal);
        assertEquals(0, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(bridgeDevice)));
    }

    @Test
    @DisplayName("E2.H a device's grant survives being re-derived from a persisted id")
    void grantFollowsThePersistedIdNotTheInstance() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(bridgeDevice.deviceId), EnumSet.of(SecurityPermissions.EXTRACT));
        // Same id, different object -- as after a chunk reload.
        FakeDevice reloaded = new FakeDevice(bridgeDevice.deviceId);
        assertEquals(64, secured.extract(COBBLE, 64, Actionable.MODULATE, deviceSource(reloaded)));
    }

    @Test
    @DisplayName("visibility is not access: a denied device can still SEE the network contents")
    void readsAreNotGated() {
        makeSecuredNetwork();
        KeyCounter counter = new KeyCounter();
        secured.getAvailableStacks(counter);
        assertEquals(1000, counter.get(COBBLE),
                "browsing stays open, matching AE2's own terminal semantics");
        assertEquals(0, secured.extract(COBBLE, 1, Actionable.MODULATE, deviceSource(bridgeDevice)));
    }

    // ============================================================ ROUND 23: the DEVICE CRAFT matrix
    //
    // Every case below asks the REAL SecurityService the same question AE2's own
    // CraftingService.submitJob asks it (CraftingService.java:368):
    //
    //     grid.getService(ISecurityService.class).hasPermission(src, SecurityPermissions.CRAFT)
    //
    // That is the actual production authorization call, reached with the actual production action
    // source the bridge builds. No bridge code is asked whether it thinks it is allowed, and no
    // permission decision is mocked. The bridge's own CRAFT+EXTRACT fulfilment policy is a separate,
    // clearly-labelled layer on top and is tested in Round23AutocraftingTest.

    /** Exactly the question CraftingService.submitJob asks before it will start a job. */
    private boolean craftAllowed(FakeDevice device) {
        return security.hasPermission(deviceSource(device), SecurityPermissions.CRAFT);
    }

    private boolean extractAllowed(FakeDevice device) {
        return security.hasPermission(deviceSource(device), SecurityPermissions.EXTRACT);
    }

    @Test
    @DisplayName("R23.C0 LEGACY: an unsecured network answers CRAFT the same way it answers EXTRACT")
    void legacyCraft() {
        makeLegacyNetwork();
        assertTrue(craftAllowed(bridgeDevice),
                "a LEGACY network must stay vanilla-open; the bridge introduces no security of its own");
        assertTrue(extractAllowed(bridgeDevice));
    }

    @Test
    @DisplayName("R23.C1 SECURED, no grants at all -> CRAFT denied")
    void securedNoGrantDeniesCraft() {
        makeSecuredNetwork();
        assertFalse(craftAllowed(bridgeDevice));
        assertFalse(extractAllowed(bridgeDevice));
    }

    @Test
    @DisplayName("R23.C2 a PLAYER granted CRAFT does not leak it to the device")
    void playerCraftDoesNotLeak() {
        makeSecuredNetwork();
        domain.setPermissions(PrincipalId.ofPlayer(otherPlayerId),
                EnumSet.allOf(SecurityPermissions.class));
        assertTrue(domain.getEffectivePermissions(PrincipalId.ofPlayer(otherPlayerId))
                .contains(SecurityPermissions.CRAFT),
                "setup failed: the player never received CRAFT, so this would pass vacuously");

        assertFalse(craftAllowed(bridgeDevice),
                "a player's CRAFT grant authorised a device. That is the leak the machine action "
                        + "source exists to prevent");
    }

    @Test
    @DisplayName("R23.C3 a grant of CRAFT to ANOTHER device does not leak to ours")
    void otherDeviceCraftDoesNotLeak() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(otherDevice.getDeviceId()),
                EnumSet.of(SecurityPermissions.CRAFT, SecurityPermissions.EXTRACT));
        assertTrue(craftAllowed(otherDevice), "setup failed: the other device has no CRAFT");
        assertFalse(craftAllowed(bridgeDevice));
    }

    @Test
    @DisplayName("R23.C4 EXTRACT does not imply CRAFT")
    void extractDoesNotImplyCraft() {
        makeSecuredNetwork();
        domain.setPermissions(PrincipalId.ofDevice(bridgeDevice.getDeviceId()),
                EnumSet.of(SecurityPermissions.EXTRACT));
        assertTrue(extractAllowed(bridgeDevice));
        assertFalse(craftAllowed(bridgeDevice),
                "EXTRACT implied CRAFT; the two permissions are supposed to be independent");
    }

    @Test
    @DisplayName("R23.C5 CRAFT does not imply EXTRACT")
    void craftDoesNotImplyExtract() {
        makeSecuredNetwork();
        domain.setPermissions(PrincipalId.ofDevice(bridgeDevice.getDeviceId()),
                EnumSet.of(SecurityPermissions.CRAFT));
        assertTrue(craftAllowed(bridgeDevice));
        assertFalse(extractAllowed(bridgeDevice),
                "CRAFT implied EXTRACT; a CRAFT-only device could then take items out");
        // And the real storage boundary agrees, which is what actually matters:
        assertEquals(0, secured.extract(COBBLE, 8, Actionable.MODULATE, deviceSource(bridgeDevice)),
                "a CRAFT-only device extracted from the real security-aware storage");
    }

    @Test
    @DisplayName("R23.C6 CRAFT + EXTRACT -> both allowed, and the real storage really yields")
    void craftAndExtract() {
        makeSecuredNetwork();
        domain.setPermissions(PrincipalId.ofDevice(bridgeDevice.getDeviceId()),
                EnumSet.of(SecurityPermissions.CRAFT, SecurityPermissions.EXTRACT));
        assertTrue(craftAllowed(bridgeDevice));
        assertTrue(extractAllowed(bridgeDevice));
        assertEquals(8, secured.extract(COBBLE, 8, Actionable.MODULATE, deviceSource(bridgeDevice)));
    }

    @Test
    @DisplayName("R23.C7 INJECT-only -> neither CRAFT nor EXTRACT")
    void injectOnly() {
        makeSecuredNetwork();
        domain.setPermissions(PrincipalId.ofDevice(bridgeDevice.getDeviceId()),
                EnumSet.of(SecurityPermissions.INJECT));
        assertFalse(craftAllowed(bridgeDevice));
        assertFalse(extractAllowed(bridgeDevice));
    }

    @Test
    @DisplayName("R23.C8 EVERYONE granted CRAFT reaches the device, per the ACL's own semantics")
    void everyoneCraft() {
        makeSecuredNetwork();
        assertFalse(craftAllowed(bridgeDevice));
        domain.grant(PrincipalId.EVERYONE, EnumSet.of(SecurityPermissions.CRAFT));
        assertTrue(craftAllowed(bridgeDevice),
                "EVERYONE is part of every principal's effective permissions; the bridge does not "
                        + "second-guess that, it only reports what the network answers");
        assertFalse(extractAllowed(bridgeDevice),
                "granting EVERYONE only CRAFT must not have granted EXTRACT too");
    }

    @Test
    @DisplayName("R23.C9 an anonymous machine gets only what EVERYONE has, never a device grant")
    void anonymousMachine() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(bridgeDevice.getDeviceId()),
                EnumSet.of(SecurityPermissions.CRAFT));
        assertFalse(craftAllowed(anonymousMachine),
                "a machine with no IDeviceIdentity picked up another device's CRAFT grant");
    }

    @Test
    @DisplayName("R23.C10 the OWNER's rights do not become the device's rights")
    void ownerRightsDoNotLeakToDevice() {
        makeSecuredNetwork();
        assertTrue(domain.isOwner(ownerId), "setup failed: the domain has no owner");
        assertTrue(security.hasPermission(IActionSource.ofPlayer(fakePlayer(ownerId)),
                SecurityPermissions.CRAFT), "setup failed: the owner cannot craft");

        assertFalse(craftAllowed(bridgeDevice),
                "the owner's implicit full access became the device's access");
        // And it does not leak through a player+machine source either -- AE2 resolves the player
        // first, so building the source that way would silently make the OWNER the actor.
        assertTrue(security.hasPermission(
                IActionSource.ofPlayer(fakePlayer(ownerId), bridgeDevice), SecurityPermissions.CRAFT),
                "this is exactly why the bridge never builds a player-bearing source: AE2 answers as "
                        + "the OWNER here, not as the device");
    }

    @Test
    @DisplayName("R23.C11 a CRAFT revoke takes effect immediately, with no cached decision")
    void craftRevokeIsImmediate() {
        makeSecuredNetwork();
        var principal = PrincipalId.ofDevice(bridgeDevice.getDeviceId());
        domain.setPermissions(principal,
                EnumSet.of(SecurityPermissions.CRAFT, SecurityPermissions.EXTRACT));
        assertTrue(craftAllowed(bridgeDevice));

        domain.revokeAll(principal);

        assertFalse(craftAllowed(bridgeDevice), "a revoked CRAFT was still answered as allowed");
        assertFalse(extractAllowed(bridgeDevice));
    }

    @Test
    @DisplayName("R23.C12 a replaced device is a new principal and inherits no CRAFT")
    void newDeviceInheritsNothing() {
        makeSecuredNetwork();
        domain.setPermissions(PrincipalId.ofDevice(bridgeDevice.getDeviceId()),
                EnumSet.of(SecurityPermissions.CRAFT, SecurityPermissions.EXTRACT));
        assertTrue(craftAllowed(bridgeDevice));

        FakeDevice replacement = new FakeDevice(UUID.randomUUID());

        assertFalse(craftAllowed(replacement),
                "breaking and replacing the bridge handed the new block the old block's CRAFT grant");
    }

    // ================================================================== helpers

    /**
     * Hands the service an in-memory registry through its package-private test seam.
     * <p>
     * Reflection is used purely to cross a package boundary that the modular test runtime will not
     * let this file live inside. Nothing about the permission logic is bypassed or replaced.
     */
    private static void installRegistry(SecurityService service, SecurityDomainRegistry registry) {
        try {
            var seam = SecurityService.class.getDeclaredMethod("setRegistryForTesting",
                    SecurityDomainRegistry.class);
            seam.setAccessible(true);
            seam.invoke(service, registry);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("AE2's SecurityService test seam is no longer reachable; "
                    + "the security matrix cannot run against the real service", e);
        }
    }

    /** A machine that optionally carries a persistent device identity. */
    private static final class FakeDevice implements IActionHost, IDeviceIdentity {
        private final UUID deviceId;

        FakeDevice(UUID deviceId) {
            this.deviceId = deviceId;
        }

        @Override
        public UUID getDeviceId() {
            // A machine that returns null here is treated by AE2 as having no identity at all.
            return deviceId;
        }

        /**
         * Round 29: returns a real node whose owner is this device.
         * <p/>
         * This used to return {@code null}. That was fine while AE2 read the identity straight off the object handed
         * to {@code ofMachine(...)}, but Round 27 closed that hole - a claim with no grid node is no longer a device -
         * and a null here therefore stopped representing what the bridge actually is. {@code BridgeBlockEntity} owns a
         * real {@code GridHelper.createManagedNode(this, ...)} and always did; only this fixture was stale, which is
         * why the physical GameTests kept passing while these unit tests did not.
         * <p/>
         * No assertion changed: the fixture now models the production shape instead of a shape AE2 rightly rejects.
         */
        @Override
        public IGridNode getActionableNode() {
            return nodeOwnedBy(this);
        }
    }

    /** A node whose {@code getOwner()} is the given device - the shape every real AE2 machine has. */
    private static IGridNode nodeOwnedBy(Object owner) {
        return (IGridNode) Proxy.newProxyInstance(BridgeSecurityMatrixTest.class.getClassLoader(),
                new Class<?>[] { IGridNode.class }, (p, m, a) -> switch (m.getName()) {
                    case "getOwner" -> owner;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "node(" + owner + ")";
                    default -> primitiveDefault(m.getReturnType());
                });
    }

    /** Real MEStorage, so the decorator has something genuine to delegate to (or refuse to). */
    private static final class CountingStorage implements MEStorage {
        private final AEItemKey key = AEItemKey.of(Items.COBBLESTONE);
        private long amount;
        long extractedTotal;
        int extractCalls;

        CountingStorage(long amount) {
            this.amount = amount;
        }

        @Override
        public long insert(AEKey what, long amount, Actionable mode, IActionSource source) {
            if (mode == Actionable.MODULATE) {
                this.amount += amount;
            }
            return amount;
        }

        @Override
        public long extract(AEKey what, long requested, Actionable mode, IActionSource source) {
            extractCalls++;
            long moved = Math.min(requested, amount);
            if (mode == Actionable.MODULATE) {
                amount -= moved;
                extractedTotal += moved;
            }
            return moved;
        }

        @Override
        public void getAvailableStacks(KeyCounter out) {
            out.add(key, amount);
        }

        @Override
        public Component getDescription() {
            return Component.literal("test storage");
        }
    }

    private static IGridNode fakeNode() {
        return (IGridNode) Proxy.newProxyInstance(BridgeSecurityMatrixTest.class.getClassLoader(),
                new Class<?>[] { IGridNode.class }, (p, m, a) -> switch (m.getName()) {
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "node";
                    default -> primitiveDefault(m.getReturnType());
                });
    }

    private static IGrid fakeGrid(List<IGridNode> nodes) {
        return (IGrid) Proxy.newProxyInstance(BridgeSecurityMatrixTest.class.getClassLoader(),
                new Class<?>[] { IGrid.class }, (p, m, a) -> switch (m.getName()) {
                    case "getNodes" -> nodes;
                    case "getPivot" -> nodes.isEmpty() ? null : nodes.get(0);
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "grid";
                    default -> primitiveDefault(m.getReturnType());
                });
    }

    /**
     * A stand-in Player. {@link SecurityService} reads exactly one thing from a player -- its UUID --
     * so that is the only behaviour stubbed. Mockito is used here purely because {@code Player} is a
     * heavyweight concrete entity class that cannot be proxied; no permission decision is ever
     * mocked in this file.
     */
    private static Player fakePlayer(UUID id) {
        Player player = org.mockito.Mockito.mock(Player.class);
        org.mockito.Mockito.when(player.getUUID()).thenReturn(id);
        return player;
    }

    private static Object primitiveDefault(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == void.class) {
            return null;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0d;
        }
        if (type == float.class) {
            return 0.0f;
        }
        return 0;
    }

    /**
     * Round 32: AE2 stopped accepting a machine's word for its own identity. A device is now something AE2 can locate
     * (a block entity or a part) whose identity the device registry holds. These fixtures modelled a device as a plain
     * object, which is precisely the assertion that is no longer trusted - so they now build the production shape: a
     * block entity at a real position, registered under the id the test grants.
     */
    private appeng.api.networking.security.IActionSource registeredDeviceSource(java.util.UUID deviceId) {
        // One device id is one machine: a device that keeps asking must keep resolving to the same principal,
        // exactly as a block entity does when it is asked twice at the same position.
        var pos = DEVICE_POSITIONS.computeIfAbsent(deviceId,
                id -> new net.minecraft.core.BlockPos(NEXT_DEVICE_POS.incrementAndGet(), 64, 0));
        var level = org.mockito.Mockito.mock(net.minecraft.server.level.ServerLevel.class);
        org.mockito.Mockito.when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);

        var owner = org.mockito.Mockito.mock(net.minecraft.world.level.block.entity.BlockEntity.class,
                org.mockito.Mockito.withSettings()
                        .extraInterfaces(appeng.api.networking.security.IDeviceIdentity.class));
        org.mockito.Mockito.when(owner.getLevel()).thenReturn(level);
        org.mockito.Mockito.when(owner.getBlockPos()).thenReturn(pos);
        org.mockito.Mockito.when(((appeng.api.networking.security.IDeviceIdentity) owner).getDeviceId())
                .thenReturn(deviceId);

        var key = new appeng.me.security.MachineKey(net.minecraft.world.level.Level.OVERWORLD.identifier(), pos,
                appeng.me.security.MachineKey.BLOCK_SLOT);
        deviceRegistry.resolveOrRegister(key, deviceId);

        var node = org.mockito.Mockito.mock(appeng.api.networking.IGridNode.class);
        org.mockito.Mockito.when(node.getOwner()).thenReturn(owner);
        org.mockito.Mockito.when(node.getLevel()).thenReturn(level);
        return new appeng.me.helpers.MachineSource(() -> node);
    }

    private static final java.util.concurrent.atomic.AtomicInteger NEXT_DEVICE_POS =
            new java.util.concurrent.atomic.AtomicInteger();

    private final java.util.Map<java.util.UUID, net.minecraft.core.BlockPos> DEVICE_POSITIONS =
            new java.util.HashMap<>();

    private final appeng.me.security.DevicePrincipalRegistry deviceRegistry =
            appeng.me.security.DevicePrincipalRegistry.createForTesting();

    private static void installDeviceRegistry(appeng.me.security.SecurityService service,
            appeng.me.security.DevicePrincipalRegistry registry) {
        try {
            var seam = appeng.me.security.SecurityService.class.getDeclaredMethod("setDeviceRegistryForTesting",
                    appeng.me.security.DevicePrincipalRegistry.class);
            seam.setAccessible(true);
            seam.invoke(service, registry);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("AE2's device-registry test seam is no longer reachable", e);
        }
    }


    /**
     * Round 32 negative control for the fixture conversion itself. The matrix above now builds devices that the
     * registry has issued a principal to; that could hide the very property it is meant to test. So: a device that
     * AE2 cannot locate, or that was never issued a principal, must be denied even when the ACL names the UUID it
     * claims. If this test ever passes trivially, the conversion has been faked.
     */
    @Test
    void unlocatableDeviceIsDeniedEvenWhenTheAclNamesItsClaimedId() {
        makeSecuredNetwork();
        var claimed = UUID.randomUUID();
        domain.setPermissions(PrincipalId.ofDevice(claimed),
                EnumSet.of(SecurityPermissions.EXTRACT, SecurityPermissions.INJECT, SecurityPermissions.CRAFT));

        // Exactly the shape the fixtures used before Round 32: a machine asserting its own identity.
        var unlocatable = IActionSource.ofMachine(new FakeDevice(claimed));

        assertFalse(security.hasPermission(unlocatable, SecurityPermissions.EXTRACT));
        assertFalse(security.hasPermission(unlocatable, SecurityPermissions.INJECT));
        assertFalse(security.hasPermission(unlocatable, SecurityPermissions.CRAFT));
        assertEquals(0, secured.extract(COBBLE, 8, Actionable.MODULATE, unlocatable));
    }

}
