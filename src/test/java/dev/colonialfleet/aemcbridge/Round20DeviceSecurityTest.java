package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import appeng.api.config.Actionable;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.security.IDeviceIdentity;
import appeng.api.networking.security.PrincipalId;
import appeng.api.networking.security.SecurityDomainState;
import appeng.api.networking.security.SecurityPermissions;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;
import appeng.me.security.SecurityAwareMEStorage;
import appeng.me.security.SecurityDomain;
import appeng.me.security.SecurityDomainRegistry;
import appeng.me.security.SecurityService;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.chat.Component;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Round 20 group A -- the parts of the DEVICE security matrix Round 19 did not cover, plus the
 * regression proof that a <em>persisted</em> device UUID is what reaches
 * {@code SecurityService.resolvePrincipal}'s machine branch.
 *
 * <h2>All production AE2 code</h2>
 * As in {@code BridgeSecurityMatrixTest}, every decision below is made by the real
 * {@link SecurityService}, the real {@link SecurityDomainRegistry}, a real {@link SecurityDomain} ACL
 * and the real {@link SecurityAwareMEStorage} decorator. Nothing here mocks a permission, and no
 * assertion asks the bridge what it believes about its own rights.
 */
@BootstrapMinecraft
class Round20DeviceSecurityTest {

    private static final String TAG_DEVICE_ID = "deviceId";

    private AEItemKey cobble;
    private CountingStorage backing;
    private SecurityService security;
    private SecurityDomainRegistry registry;
    private SecurityDomain domain;
    private SecurityAwareMEStorage secured;
    private UUID ownerId;
    private FakeDevice bridgeDevice;

    @BeforeEach
    void setUp() {
        cobble = AEItemKey.of(Items.COBBLESTONE);
        backing = new CountingStorage(1000);
        ownerId = UUID.randomUUID();
        bridgeDevice = new FakeDevice(UUID.randomUUID());
    }

    private void makeSecuredNetwork() {
        security = new SecurityService(fakeGrid(List.of(fakeNode())));
        registry = SecurityDomainRegistry.createForTesting();
        installRegistry(security, registry);
        installDeviceRegistry(security, deviceRegistry);
        domain = registry.getDomain(security.bootstrapDomain(ownerId));
        secured = new SecurityAwareMEStorage(backing, security);
        assertEquals(SecurityDomainState.SECURED, security.getState());
    }

    private IActionSource source(FakeDevice device) {
        // Round 32: registry-backed shape; see registeredDeviceSource.
        return device.deviceId == null ? IActionSource.ofMachine(device)
                : registeredDeviceSource(device.deviceId);
    }

    // ---------------------------------------------------------------- new matrix rows

    @Test
    @DisplayName("A1 this DEVICE granted only INJECT -> EXTRACT is denied")
    void injectOnlyGrantDeniesExtract() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(bridgeDevice.deviceId), EnumSet.of(SecurityPermissions.INJECT));

        assertTrue(security.hasPermission(source(bridgeDevice), SecurityPermissions.INJECT));
        assertFalse(security.hasPermission(source(bridgeDevice), SecurityPermissions.EXTRACT));
        assertEquals(0, secured.extract(cobble, 64, Actionable.MODULATE, source(bridgeDevice)));
        assertEquals(0, backing.extractedTotal);
    }

    @Test
    @DisplayName("A2 EVERYONE granted EXTRACT -> the real ACL semantics decide, and the bridge inherits them")
    void everyoneGrantSemantics() {
        makeSecuredNetwork();
        // Before: an identified device with no grant of its own is denied.
        assertEquals(0, secured.extract(cobble, 64, Actionable.MODULATE, source(bridgeDevice)));

        domain.grant(PrincipalId.EVERYONE, EnumSet.of(SecurityPermissions.EXTRACT));

        // After: whatever the shipped ACL says about EVERYONE is what the bridge observes. This
        // asserts the real behaviour rather than a preferred one -- the test reads the domain's own
        // answer and requires the storage decorator to agree with it, so the two can never drift.
        boolean aclAllows = security.hasPermission(source(bridgeDevice), SecurityPermissions.EXTRACT);
        long moved = secured.extract(cobble, 64, Actionable.MODULATE, source(bridgeDevice));
        assertEquals(aclAllows ? 64 : 0, moved,
                "the storage decorator must return exactly what the ACL decided");
    }

    @Test
    @DisplayName("A3 a conflicting grant set never widens what the device may do")
    void conflictingGrantsNeverWiden() {
        makeSecuredNetwork();
        var principal = PrincipalId.ofDevice(bridgeDevice.deviceId);

        // Grant, revoke, and grant an unrelated permission: at no point may EXTRACT appear by accident.
        domain.grant(principal, EnumSet.of(SecurityPermissions.EXTRACT));
        assertEquals(64, secured.extract(cobble, 64, Actionable.MODULATE, source(bridgeDevice)));

        domain.revokeAll(principal);
        domain.grant(principal, EnumSet.of(SecurityPermissions.CRAFT, SecurityPermissions.INJECT));

        assertFalse(security.hasPermission(source(bridgeDevice), SecurityPermissions.EXTRACT),
                "CRAFT + INJECT must never add up to EXTRACT");
        assertEquals(0, secured.extract(cobble, 64, Actionable.MODULATE, source(bridgeDevice)));
    }

    @Test
    @DisplayName("A4 the grant follows the PERSISTED UUID through a real save/load round trip")
    void grantFollowsPersistedUuidAcrossSaveLoad() {
        makeSecuredNetwork();
        UUID minted = bridgeDevice.deviceId;
        domain.grant(PrincipalId.ofDevice(minted), EnumSet.of(SecurityPermissions.EXTRACT));

        // The exact persistence the block entity performs: same tag name, same codec.
        var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        output.store(TAG_DEVICE_ID, UUIDUtil.CODEC, minted);
        var input = TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY,
                output.buildResult());
        UUID reloaded = input.read(TAG_DEVICE_ID, UUIDUtil.CODEC).orElse(null);

        assertNotNull(reloaded);
        assertEquals(minted, reloaded, "the device identity must survive the round trip unchanged");

        // A brand-new device object carrying only the reloaded id -- as after a server restart.
        FakeDevice afterRestart = new FakeDevice(reloaded);
        assertEquals(PrincipalId.ofDevice(minted), PrincipalId.ofDevice(reloaded),
                "the principal derived from the reloaded id must be the same principal");
        assertEquals(64, secured.extract(cobble, 64, Actionable.MODULATE, source(afterRestart)),
                "and the grant made before the restart must still authorize it");
    }

    @Test
    @DisplayName("A5 a device whose id was NOT persisted is a different principal and stays denied")
    void aRegeneratedIdLosesTheGrant() {
        makeSecuredNetwork();
        domain.grant(PrincipalId.ofDevice(bridgeDevice.deviceId), EnumSet.of(SecurityPermissions.EXTRACT));

        // The bug this guards against: minting a fresh UUID on load instead of reading the stored one.
        FakeDevice regenerated = new FakeDevice(UUID.randomUUID());
        assertEquals(0, secured.extract(cobble, 64, Actionable.MODULATE, source(regenerated)),
                "a device that regenerates its id silently loses every grant made to it");
    }

    // ---------------------------------------------------------------- permission-ask audit

    @Test
    @DisplayName("A6 the bridge's production source never names a privileged permission")
    void bridgeNeverAsksForPrivilegedPermissions() throws IOException {
        var forbidden = List.of(
                SecurityPermissions.BUILD,
                SecurityPermissions.SECURITY,
                SecurityPermissions.WIRELESS_ACCESS,
                SecurityPermissions.DIMENSIONAL_ACCESS,
                SecurityPermissions.QUANTUM_VIEW,
                SecurityPermissions.QUANTUM_ROUTE,
                SecurityPermissions.QUANTUM_ISSUE,
                SecurityPermissions.QUANTUM_REWRITE,
                SecurityPermissions.QUANTUM_REVOKE);

        List<String> violations = new ArrayList<>();
        for (Path file : productionSources()) {
            String body = Files.readString(file, StandardCharsets.UTF_8);
            for (var permission : forbidden) {
                if (body.contains("SecurityPermissions." + permission.name())) {
                    violations.add(file.getFileName() + " -> " + permission.name());
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "the bridge must ask for EXTRACT and nothing else; found: " + violations);
    }

    @Test
    @DisplayName("A7 the only SecurityPermissions constants the bridge mentions at all are EXTRACT and CRAFT")
    void theOnlyPermissionsMentionedAreExtractAndCraft() throws IOException {
        // ROUND 23 WIDENED THIS BY EXACTLY ONE CONSTANT, AND THE REASON IS THE ROUND ITSELF.
        //
        // Round 20 pinned the vocabulary at {EXTRACT} because a bridge that only moved stored items
        // had no honest reason to name anything else. Round 23 orders items MADE, which AE2 gates on
        // a separate SecurityPermissions.CRAFT -- correctly, since CRAFT does not imply EXTRACT and
        // EXTRACT does not imply CRAFT. A bridge that could not name CRAFT could not run a CRAFT
        // preflight and could not report a CRAFT denial as anything but a mystery.
        //
        // Everything else stays forbidden. In particular the assertion is still an EQUALITY against a
        // closed set, not a "does not contain INJECT" -- so a future round that reaches for BUILD,
        // SECURITY, WIRELESS_ACCESS or any QUANTUM_* still fails here without anyone having to have
        // predicted which one.
        List<String> mentioned = new ArrayList<>();
        for (Path file : productionSources()) {
            String body = Files.readString(file, StandardCharsets.UTF_8);
            for (var permission : SecurityPermissions.values()) {
                if (body.contains("SecurityPermissions." + permission.name())
                        && !mentioned.contains(permission.name())) {
                    mentioned.add(permission.name());
                }
            }
        }
        java.util.Collections.sort(mentioned);
        assertEquals(List.of(SecurityPermissions.CRAFT.name(), SecurityPermissions.EXTRACT.name()),
                mentioned,
                "the bridge's permission vocabulary must be exactly {CRAFT, EXTRACT}");
    }

    /**
     * The classes that are on the device's runtime path.
     *
     * <h2>Why two files are excluded, and why that is not a weakening</h2>
     * {@code BridgePhysicalGameTest} and {@code ColonyFixtureProbe} live under {@code src/main} for a
     * mechanical reason: a NeoForge GameTest has to be registered from the mod itself, so its class
     * cannot sit in {@code src/test}. Neither is reachable from anything the shipped device does --
     * they are only entered from {@code RegisterGameTestsEvent}.
     * <p>
     * Round 22 gave the physical fixture a real, in-world security matrix, and proving that a
     * {@code CRAFT}-only device is denied requires the test to <em>name</em> {@code CRAFT}. Scanning
     * the fixture would therefore turn a stronger proof into a failing audit, which is backwards.
     * <p>
     * The exclusion is pinned by {@link #theExclusionListIsExactlyTheGameTestScaffolding()} so it can
     * never quietly grow to cover a class that really is on the runtime path.
     */
    private static final List<String> GAMETEST_SCAFFOLDING =
            List.of("BridgePhysicalGameTest.java", "ColonyFixtureProbe.java");

    private static List<Path> productionSources() throws IOException {
        return allMainSources().stream()
                .filter(p -> !GAMETEST_SCAFFOLDING.contains(p.getFileName().toString()))
                .toList();
    }

    private static List<Path> allMainSources() throws IOException {
        Path root = Path.of(System.getProperty("aemcbridge.projectDir", "."), "src", "main", "java");
        assertTrue(Files.isDirectory(root),
                "cannot locate src/main/java from " + root.toAbsolutePath()
                        + "; every source audit in this class would pass vacuously");
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }

    @Test
    @DisplayName("A8 the permission audit's exclusion list is exactly the GameTest scaffolding, and that scaffolding is unreachable from the device")
    void theExclusionListIsExactlyTheGameTestScaffolding() throws IOException {
        List<String> all = allMainSources().stream().map(p -> p.getFileName().toString()).sorted().toList();
        List<String> audited = productionSources().stream().map(p -> p.getFileName().toString()).sorted().toList();

        List<String> excluded = new ArrayList<>(all);
        excluded.removeAll(audited);
        assertEquals(GAMETEST_SCAFFOLDING.stream().sorted().toList(), excluded.stream().sorted().toList(),
                "the set of files exempt from the permission audit changed");
        assertTrue(audited.size() >= 20,
                "only " + audited.size() + " runtime classes were audited, which is too few to be the "
                        + "whole device");

        // And the exempt classes really are unreachable from the shipped device: nothing on the
        // runtime path may name them.
        List<String> leaks = new ArrayList<>();
        for (Path file : productionSources()) {
            String body = Files.readString(file, StandardCharsets.UTF_8);
            for (String scaffold : GAMETEST_SCAFFOLDING) {
                String type = scaffold.substring(0, scaffold.length() - ".java".length());
                // AeMcBridge registers the GameTests, which is the one legitimate reference.
                if (body.contains(type) && !file.getFileName().toString().equals("AeMcBridge.java")) {
                    leaks.add(file.getFileName() + " references " + type);
                }
            }
        }
        assertEquals(List.of(), leaks,
                "a runtime class references GameTest scaffolding, so the exclusion no longer describes "
                        + "code that is off the device's path");
    }

    // ---------------------------------------------------------------- helpers

    private static void installRegistry(SecurityService service, SecurityDomainRegistry registry) {
        try {
            var seam = SecurityService.class.getDeclaredMethod("setRegistryForTesting",
                    SecurityDomainRegistry.class);
            seam.setAccessible(true);
            seam.invoke(service, registry);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("AE2's SecurityService test seam is no longer reachable", e);
        }
    }

    private static final class FakeDevice implements IActionHost, IDeviceIdentity {
        private final UUID deviceId;

        FakeDevice(UUID deviceId) {
            this.deviceId = deviceId;
        }

        @Override
        public UUID getDeviceId() {
            return deviceId;
        }

        /**
         * Round 29: a real node owned by this device. See BridgeSecurityMatrixTest for the full note - in short, AE2
         * stopped accepting a device claim with no grid node in Round 27, and {@code BridgeBlockEntity} has always had
         * one. Only this fixture was stale; no assertion changed.
         */
        @Override
        public IGridNode getActionableNode() {
            return nodeOwnedBy(this);
        }
    }

    /** A node whose {@code getOwner()} is the given device - the shape every real AE2 machine has. */
    private static IGridNode nodeOwnedBy(Object owner) {
        return (IGridNode) java.lang.reflect.Proxy.newProxyInstance(
                Round20DeviceSecurityTest.class.getClassLoader(),
                new Class<?>[] { IGridNode.class }, (p, m, a) -> switch (m.getName()) {
                    case "getOwner" -> owner;
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "node(" + owner + ")";
                    default -> primitiveDefault(m.getReturnType());
                });
    }

    private static final class CountingStorage implements MEStorage {
        private final AEItemKey key = AEItemKey.of(Items.COBBLESTONE);
        private long amount;
        long extractedTotal;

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
        return (IGridNode) Proxy.newProxyInstance(Round20DeviceSecurityTest.class.getClassLoader(),
                new Class<?>[] { IGridNode.class }, (p, m, a) -> switch (m.getName()) {
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "node";
                    default -> primitiveDefault(m.getReturnType());
                });
    }

    private static IGrid fakeGrid(List<IGridNode> nodes) {
        return (IGrid) Proxy.newProxyInstance(Round20DeviceSecurityTest.class.getClassLoader(),
                new Class<?>[] { IGrid.class }, (p, m, a) -> switch (m.getName()) {
                    case "getNodes" -> nodes;
                    case "getPivot" -> nodes.isEmpty() ? null : nodes.get(0);
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "grid";
                    default -> primitiveDefault(m.getReturnType());
                });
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

}
