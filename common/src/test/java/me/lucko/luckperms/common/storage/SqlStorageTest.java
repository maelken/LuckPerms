/*
 * This file is part of LuckPerms, licensed under the MIT License.
 *
 *  Copyright (c) lucko (Luck) <luck@lucko.me>
 *  Copyright (c) contributors
 *
 *  Permission is hereby granted, free of charge, to any person obtaining a copy
 *  of this software and associated documentation files (the "Software"), to deal
 *  in the Software without restriction, including without limitation the rights
 *  to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 *  copies of the Software, and to permit persons to whom the Software is
 *  furnished to do so, subject to the following conditions:
 *
 *  The above copyright notice and this permission notice shall be included in all
 *  copies or substantial portions of the Software.
 *
 *  THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 *  IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 *  FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 *  AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 *  LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 *  OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 *  SOFTWARE.
 */

package me.lucko.luckperms.common.storage;

import com.google.common.collect.ImmutableSet;
import me.lucko.luckperms.common.actionlog.LoggedAction;
import me.lucko.luckperms.common.context.ImmutableContextSetImpl;
import me.lucko.luckperms.common.model.Track;
import me.lucko.luckperms.common.model.User;
import me.lucko.luckperms.common.model.manager.group.GroupManager;
import me.lucko.luckperms.common.model.manager.group.StandardGroupManager;
import me.lucko.luckperms.common.model.manager.user.StandardUserManager;
import me.lucko.luckperms.common.model.manager.user.UserManager;
import me.lucko.luckperms.common.node.types.Inheritance;
import me.lucko.luckperms.common.node.types.Permission;
import me.lucko.luckperms.common.plugin.LuckPermsPlugin;
import me.lucko.luckperms.common.storage.implementation.StorageImplementation;
import me.lucko.luckperms.common.storage.implementation.sql.SqlRowId;
import me.lucko.luckperms.common.storage.implementation.sql.SqlStorage;
import me.lucko.luckperms.common.storage.implementation.sql.StatementProcessor;
import me.lucko.luckperms.common.storage.implementation.sql.connection.ConnectionFactory;
import me.lucko.luckperms.common.storage.implementation.sql.connection.file.H2ConnectionFactory;
import me.lucko.luckperms.common.storage.implementation.sql.connection.file.NonClosableConnection;
import me.lucko.luckperms.common.util.Predicates;
import net.luckperms.api.actionlog.Action;
import net.luckperms.api.model.data.DataType;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.track.DemotionResult;
import net.luckperms.api.track.PromotionResult;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

public class SqlStorageTest extends AbstractStorageTest {

    @Override
    protected StorageImplementation makeStorage(LuckPermsPlugin plugin) throws Exception {
        return new SqlStorage(plugin, new TestH2ConnectionFactory(), "luckperms_");
    }

    @Test
    public void testRecreateTables() throws Exception {
        SqlStorage sql = (SqlStorage) this.storage;

        LoggedAction testAction = LoggedAction.build()
                .source(UUID.randomUUID())
                .sourceName("Test")
                .targetType(Action.Target.Type.TRACK)
                .targetName("test")
                .description("test ")
                .timestamp(Instant.now())
                .build();

        // perform an action - ensure it works
        this.storage.logAction(testAction);

        // delete the table
        try (Connection c = sql.getConnectionFactory().getConnection()) {
            c.createStatement().execute("DROP TABLE `luckperms_actions`");
        }

        // perform the action again - expect an exception
        assertThrows(SQLException.class, () -> this.storage.logAction(testAction));

        // recreate the table & repeat the action, ensure it works
        this.storage.init();
        this.storage.logAction(testAction);
    }

    @Test
    public void testConsecutiveTrackPromotionsAndDemotions() throws Exception {
        StandardUserManager userManager = new StandardUserManager(this.plugin);
        StandardGroupManager groupManager = new StandardGroupManager(this.plugin);

        //noinspection unchecked,rawtypes
        when(this.plugin.getUserManager()).thenReturn((UserManager) userManager);
        //noinspection unchecked,rawtypes
        lenient().when(this.plugin.getGroupManager()).thenReturn((GroupManager) groupManager);

        groupManager.getOrMake("r1");
        groupManager.getOrMake("r2");
        groupManager.getOrMake("r3");
        groupManager.getOrMake("r4");

        Track track = new Track("rankup", this.plugin);
        track.setGroups(List.of("r1", "r2", "r3", "r4"));

        UUID uuid = UUID.randomUUID();
        String username = "Player1";
        InheritanceNode defaultNode = Inheritance.builder(GroupManager.DEFAULT_GROUP_NAME).build();

        // Persist user starting at r1, then unload and reload so r1 has a SqlRowId from the database
        this.storage.savePlayerData(uuid, username);
        User user = this.storage.loadUser(uuid, username);
        user.setNode(DataType.NORMAL, Inheritance.builder("r1").build(), false);
        this.storage.saveUser(user);
        userManager.unload(uuid);

        // Player joins (loaded from DB with SqlRowId attached to r1)
        user = this.storage.loadUser(uuid, username);
        assertEquals(ImmutableSet.of(defaultNode, Inheritance.builder("r1").build()), user.normalData().asSet());

        // 1st promote: r1 -> r2 (user remains loaded in memory, like an online player)
        PromotionResult p1 = track.promote(user, ImmutableContextSetImpl.EMPTY, Predicates.alwaysTrue(), null, true);
        assertEquals(PromotionResult.Status.SUCCESS, p1.getStatus());
        this.storage.saveUser(user);

        // 2nd promote: reload from DB (as UserParentCommand does), then promote r2 -> r3
        user = this.storage.loadUser(uuid, username);
        PromotionResult p2 = track.promote(user, ImmutableContextSetImpl.EMPTY, Predicates.alwaysTrue(), null, true);
        assertEquals(PromotionResult.Status.SUCCESS, p2.getStatus());
        this.storage.saveUser(user);

        // Reload and verify r2 was actually removed from SQL (not left behind alongside r3)
        user = this.storage.loadUser(uuid, username);
        assertEquals(ImmutableSet.of(defaultNode, Inheritance.builder("r3").build()), user.normalData().asSet());

        // 3rd promote: r3 -> r4 (must succeed, not AMBIGUOUS_CALL)
        PromotionResult p3 = track.promote(user, ImmutableContextSetImpl.EMPTY, Predicates.alwaysTrue(), null, true);
        assertEquals(PromotionResult.Status.SUCCESS, p3.getStatus());
        this.storage.saveUser(user);

        user = this.storage.loadUser(uuid, username);
        assertEquals(ImmutableSet.of(defaultNode, Inheritance.builder("r4").build()), user.normalData().asSet());

        // Consecutive demotions: r4 -> r3 -> r2
        DemotionResult d1 = track.demote(user, ImmutableContextSetImpl.EMPTY, Predicates.alwaysTrue(), null, true);
        assertEquals(DemotionResult.Status.SUCCESS, d1.getStatus());
        this.storage.saveUser(user);

        user = this.storage.loadUser(uuid, username);
        DemotionResult d2 = track.demote(user, ImmutableContextSetImpl.EMPTY, Predicates.alwaysTrue(), null, true);
        assertEquals(DemotionResult.Status.SUCCESS, d2.getStatus());
        this.storage.saveUser(user);

        user = this.storage.loadUser(uuid, username);
        assertEquals(ImmutableSet.of(defaultNode, Inheritance.builder("r2").build()), user.normalData().asSet());
    }

    @Test
    public void testStaleSqlRowIdFallbackOnDelete() throws Exception {
        StandardUserManager userManager = new StandardUserManager(this.plugin);

        //noinspection unchecked,rawtypes
        when(this.plugin.getUserManager()).thenReturn((UserManager) userManager);

        UUID uuid = UUID.randomUUID();
        String username = "Player1";
        InheritanceNode defaultNode = Inheritance.builder(GroupManager.DEFAULT_GROUP_NAME).build();
        Node keepPerm = Permission.builder().permission("test.keep").build();
        Node perm = Permission.builder().permission("test.stale").build();

        this.storage.savePlayerData(uuid, username);
        User user = this.storage.loadUser(uuid, username);
        user.setNode(DataType.NORMAL, keepPerm, false);
        user.setNode(DataType.NORMAL, perm, false);
        this.storage.saveUser(user);
        userManager.unload(uuid);

        user = this.storage.loadUser(uuid, username);

        // Simulate a node in memory carrying a stale SqlRowId (e.g. replaced externally in SQL)
        Node staleNode = perm.toBuilder().withMetadata(SqlRowId.KEY, new SqlRowId(999999L)).build();
        user.normalData().bypass().clear();
        user.normalData().bypass().addAll(List.of(defaultNode, keepPerm, staleNode));

        user.unsetNode(DataType.NORMAL, staleNode);
        this.storage.saveUser(user);

        userManager.unload(uuid);
        User reloaded = this.storage.loadUser(uuid, username);
        assertEquals(ImmutableSet.of(defaultNode, keepPerm), reloaded.normalData().asSet());
    }

    private static class TestH2ConnectionFactory implements ConnectionFactory {
        private final NonClosableConnection connection;

        TestH2ConnectionFactory() throws SQLException {
            this.connection = new NonClosableConnection(
                    DriverManager.getConnection("jdbc:h2:mem:test")
            );
        }

        @Override
        public Connection getConnection() {
            return this.connection;
        }

        @Override
        public String getImplementationName() {
            return "H2";
        }

        @Override
        public StorageMetadata getMeta() {
            return new StorageMetadata();
        }

        @Override
        public void init(LuckPermsPlugin plugin) {

        }

        @Override
        public StatementProcessor getStatementProcessor() {
            return H2ConnectionFactory.STATEMENT_PROCESSOR;
        }

        @Override
        public void shutdown() throws Exception {
            this.connection.shutdown();
        }
    }
}
