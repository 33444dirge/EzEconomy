package city.jiujiu.eco.bukkit;

import city.jiujiu.eco.storage.Accounts;
import java.sql.*;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import org.bukkit.OfflinePlayer;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WalletTest {
    @Test void vaultReadsReturnCommittedValuesWhileAnotherThreadOwnsJdbcMonitor() throws Exception {
        UUID id = UUID.randomUUID();
        OfflinePlayer player = mock(OfflinePlayer.class);
        when(player.getUniqueId()).thenReturn(id);
        try (Accounts wallet = new Accounts(DriverManager.getConnection("jdbc:sqlite::memory:"), false)) {
            VaultWallet vault = new VaultWallet(null, wallet);
            assertFalse(vault.hasAccount(player));
            assertTrue(vault.createPlayerAccount(player));
            assertTrue(vault.hasAccount(player));
            assertEquals(0, vault.getBalance(player));
            assertTrue(vault.depositPlayer(player, 3.25).transactionSuccess());
            ExecutorService region = Executors.newSingleThreadExecutor();
            try {
                synchronized (wallet) {
                    Future<Double> result = region.submit(() -> {
                        assertTrue(vault.hasAccount(player));
                        assertTrue(vault.has(player, 3.25));
                        assertFalse(vault.has(player, 3.26));
                        return vault.getBalance(player);
                    });
                    assertEquals(3.25, result.get(3, TimeUnit.SECONDS).doubleValue());
                }
            } finally { region.shutdownNow(); }
            assertFalse(vault.withdrawPlayer(player, 4).transactionSuccess());
            assertEquals(3.25, vault.getBalance(player));
            assertTrue(vault.withdrawPlayer(player, 3.25).transactionSuccess());
            assertTrue(vault.hasAccount(player));
            assertEquals(0, vault.getBalance(player));
        }
    }

    @Test void rolledBackCreationDoesNotPublishPhantomAccount() throws Exception {
        try (Accounts wallet = new Accounts(DriverManager.getConnection("jdbc:sqlite::memory:"), false)) {
            UUID id = UUID.randomUUID();
            assertThrows(Accounts.Rejected.class, () -> wallet.change(id, 1, Accounts.Change.TAKE));
            assertFalse(wallet.displayExists(id));
            assertFalse(wallet.exists(id));
        }
    }

    @Test void staleSnapshotCannotAuthorizeSecondWithdrawal(@TempDir Path directory) throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("withdraw.db");
        UUID id = UUID.randomUUID();
        OfflinePlayer player = mock(OfflinePlayer.class);
        when(player.getUniqueId()).thenReturn(id);
        try (Accounts writer = new Accounts(DriverManager.getConnection(url), false)) {
            writer.change(id, 100000000L, Accounts.Change.SET);
            try (Accounts reader = new Accounts(DriverManager.getConnection(url), false)) {
                VaultWallet vault = new VaultWallet(null, reader);
                writer.change(id, 100000000L, Accounts.Change.TAKE);
                assertTrue(vault.has(player, 1));
                assertFalse(vault.withdrawPlayer(player, 1).transactionSuccess());
                assertEquals(0, writer.balance(id));
            }
        }
    }

    @Test void mysqlTimeoutDefaultsRespectExplicitOptions() {
        assertEquals("useSSL=true&connectTimeout=3000&socketTimeout=5000", WalletDatabase.mysqlParams("useSSL=true"));
        String custom = "socketTimeout=12000&connectTimeout=2000";
        assertEquals(custom, WalletDatabase.mysqlParams(custom));
    }

    @Test void freshWalletPersistsFractionalTransfersAcrossRestart(@TempDir Path directory) throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("jiujiueco.db");
        UUID payer = UUID.randomUUID(), recipient = UUID.randomUUID();
        try (Accounts wallet = new Accounts(DriverManager.getConnection(url), false)) {
            assertEquals(0, wallet.balance(payer));
            wallet.change(payer, Accounts.units(new BigDecimal("3.00000001")), Accounts.Change.SET);
            wallet.transfer(payer, recipient, Accounts.units(new BigDecimal("2.00000001")));
        }
        try (Accounts wallet = new Accounts(DriverManager.getConnection(url), false)) {
            assertEquals(100000000L, wallet.displayBalance(payer));
            assertEquals(200000001L, wallet.displayBalance(recipient));
            assertEquals("1", Accounts.amount(wallet.balance(payer)).toPlainString());
            assertEquals("2.00000001", Accounts.amount(wallet.balance(recipient)).toPlainString());
        }
    }
    @Test void failedCreditRollsBackDebitAndFailedDebitCannotPay() throws Exception {
        try(Connection c=DriverManager.getConnection("jdbc:sqlite::memory:");Accounts a=new Accounts(c,false)){
            UUID from=UUID.randomUUID(), to=UUID.randomUUID();
            a.change(from,100,Accounts.Change.GIVE); a.change(to,Long.MAX_VALUE,Accounts.Change.SET);
            assertThrows(IllegalArgumentException.class,()->a.transfer(from,to,1));
            assertEquals(100,a.displayBalance(from));assertEquals(Long.MAX_VALUE,a.displayBalance(to));
            assertEquals(100,a.balance(from));assertEquals(Long.MAX_VALUE,a.balance(to));
            a.change(to,0,Accounts.Change.SET);assertEquals(75,a.transfer(from,to,25));
            assertThrows(IllegalArgumentException.class,()->a.transfer(from,to,76));
            assertEquals(25,a.balance(to));assertEquals(75,a.balance(from));
            assertEquals(25,a.displayBalance(to));assertEquals(75,a.displayBalance(from));
        }
    }

    @Test void sharedWalletRefreshesExternallyChangedAndDeletedDisplayedAccounts(@TempDir Path directory) throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("shared.db");
        UUID id = UUID.randomUUID();
        try (Accounts reader = new Accounts(DriverManager.getConnection(url), true);
             Accounts writer = new Accounts(DriverManager.getConnection(url), false);
             Connection external = DriverManager.getConnection(url)) {
            assertFalse(reader.displayExists(id));
            writer.create(id);
            reader.refreshDisplays();
            assertTrue(reader.displayExists(id));
            assertEquals(0, reader.displayBalance(id));
            writer.change(id, 120, Accounts.Change.SET);
            reader.refreshDisplays();
            assertEquals(120, reader.displayBalance(id));
            writer.change(id, 50, Accounts.Change.TAKE);
            reader.refreshDisplays();
            assertEquals(70, reader.displayBalance(id));
            try (PreparedStatement delete = external.prepareStatement("DELETE FROM jiujiueco_wallet WHERE player=?")) {
                delete.setString(1, id.toString());
                delete.executeUpdate();
            }
            reader.refreshDisplays();
            assertFalse(reader.displayExists(id));
            assertEquals(0, reader.displayBalance(id));
        }
    }
}
