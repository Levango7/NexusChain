/*
 * Copyright (c) [2018]
 * This file is part of the java-nexuscore
 *
 * The java-nexuscore is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * The java-nexuscore is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with the java-nexuscore. If not, see <http://www.gnu.org/licenses/>.
 */

package org.nexus.core.account;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.nexus.core.orm.TransactionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class AccountDB {
    public static final Logger logger = LoggerFactory.getLogger(AccountDB.class);
    private static final long FAILURE_LOG_INTERVAL_MS = 10_000L;

    @Autowired
    private JdbcTemplate tmpl;

    @Autowired(required = false)
    private AccountStoreHealth accountStoreHealth;

    private final AtomicLong lastFailureLogAt = new AtomicLong(0);

/*    public Account selectaccount(byte[] pubkeyhash){
        try{
            String sql="select * from account b where b.pubkeyhash=? and b.blockheight=(\n" +
                    "select MAx(a.blockheight) from account a where a.pubkeyhash=? )";
            return tmpl.queryForObject(sql,new Object[] { pubkeyhash,pubkeyhash }, new BeanPropertyRowMapper<Account>(Account.class));
        }catch (RuntimeException e){
            return null;
        }
    }*/

    public Account selectaccount(byte[] pubkeyhash) {
        try {
            String sql = "select * from account b where b.pubkeyhash=? order by b.blockheight desc LIMIT 1";
            List<Account> accounts = tmpl.query(sql, new Object[]{pubkeyhash}, new BeanPropertyRowMapper<>(Account.class));
            // 账户首次出现（如首个 coinbase 收款人）时没有行是正常语义，返回 null 由调用方初始化；
            // 不用 queryForObject，避免 EmptyResultDataAccessException 被当成 ERROR 刷屏。
            recordSuccess();
            return accounts.isEmpty() ? null : accounts.get(0);
        } catch (RuntimeException e) {
            // 查询失败不能返回 null：调用方会把“数据库不可用”误判为“新账户”，
            // 进而在零余额/零 nonce 上继续构造区块。这里统一 fail-closed。
            recordFailure("AccountDB.selectaccount", e);
            throw new AccountStoreUnavailableException("AccountDB.selectaccount failed", e);
        }
    }

    public Optional<Account> hasAccount(byte[] publicKeyHash) {
        try {
            String sql = "select * from account b where b.pubkeyhash=? order by b.blockheight desc LIMIT 1";
            List<Account> accounts = tmpl.query(sql, new Object[]{publicKeyHash}, new BeanPropertyRowMapper<>(Account.class));
            recordSuccess();
            if (accounts.size() > 0) {
                return Optional.of(accounts.get(0));
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            // 空 Optional 表示账户确实不存在；数据库故障必须向上传播，
            // 否则 StateDB 会创建零余额账户并继续执行交易。
            recordFailure("AccountDB.hasAccount", e);
            throw new AccountStoreUnavailableException("AccountDB.hasAccount failed", e);
        }
    }

    private void recordSuccess() {
        if (accountStoreHealth != null) {
            accountStoreHealth.recordSuccess();
        }
    }

    private void recordFailure(String operation, RuntimeException error) {
        if (accountStoreHealth != null) {
            accountStoreHealth.recordFailure(error);
        }
        long now = System.currentTimeMillis();
        long last = lastFailureLogAt.get();
        // 数据库短时不可用时 proposer 会每秒重试；只保留首条 WARN 和 10 秒级
        // 采样，避免把 40 秒故障刷成 40 份完整堆栈。
        if (now - last >= FAILURE_LOG_INTERVAL_MS && lastFailureLogAt.compareAndSet(last, now)) {
            logger.warn("{} failed: {} (repeats suppressed for {}s)",
                    operation, error.getMessage(), FAILURE_LOG_INTERVAL_MS / 1000);
        } else {
            logger.debug("{} failed", operation, error);
        }
    }

    public int count() {
        try {
            String sql = "select count(*) from account";
            return tmpl.queryForObject(sql, Integer.class);
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            throw new IllegalStateException("AccountDB.{} failed", e);
        }
    }

    public long getBestHeight() {
        try {
            String sql = "select COALESCE(max(blockheight),0) from account";
            return tmpl.queryForObject(sql, Long.class);
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            throw new IllegalStateException("AccountDB.{} failed", e);
        }
    }

    public long getNonce(byte[] pubkeyhash) {
        try {
            String sql = "select COALESCE(MAx(a.nonce),0) from account a where a.pubkeyhash=? ";
            return tmpl.queryForObject(sql, new Object[]{pubkeyhash}, Long.class);
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            throw new IllegalStateException("AccountDB.{} failed", e);
        }
    }

    public long getBalance(byte[] pubkeyhash) {
        try {
            String sql = "select b.balance from account b where b.pubkeyhash=? and b.blockheight =(select COALESCE(MAx(a.blockheight),0) from account a where a.pubkeyhash=?)";
            return tmpl.queryForObject(sql, new Object[]{pubkeyhash, pubkeyhash}, Long.class);
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            throw new IllegalStateException("AccountDB.{} failed", e);
        }
    }

    public int insertaccount(Account account) {
        try {
            String sql = "insert into account values(?,?,?,?,?,?,?)";
            return tmpl.update(sql, new Object[]{account.getId(), account.getBlockHeight(), account.getPubkeyHash(), account.getNonce(), account.getBalance(), account.getIncubatecost(), account.getMortgage()});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            throw new IllegalStateException("AccountDB.{} failed", e);
        }
    }

    public long getHeightBalance(byte[] pubkeyhash, int height) {
        try {
            String sql = "select c.balance from account c where c.pubkeyhash=? and c.blockheight=(\n" +
                    "select max(a.blockheight) from account a where a.pubkeyhash=? and a.blockheight<=?)";
            return tmpl.queryForObject(sql, new Object[]{pubkeyhash, pubkeyhash, height}, Long.class);
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            throw new IllegalStateException("AccountDB.{} failed", e);
        }
    }

    public int[] insertAccountList(List<Object[]> Object) {
        try {
            // 不指定 conflict target：PostgreSQL 与 H2 PostgreSQL 兼容模式均可执行。
            String sql = "insert into account(id,blockheight,pubkeyhash,nonce,balance,incubatecost,mortgage,vote) VALUES(?,?,?,?,?,?,?,?) on conflict do nothing";
            return tmpl.batchUpdate(sql, Object);
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            throw new IllegalStateException("AccountDB.{} failed", e);
        }
    }

    /**
     * 回滚支持（PLAN-014 Phase 2）：删除指定高度及以上的账户状态行。
     * 账户行按 (pubkeyHash, blockHeight) 追加；回滚后同高度数据由后续重放覆盖写入。
     *
     * @param height 起始高度（含）
     * @return 删除行数
     */
    public int deleteFromHeight(long height) {
        try {
            String sql = "delete from account where blockheight >= ?";
            return tmpl.update(sql, new Object[]{height});
        } catch (RuntimeException e) {
            logger.error("AccountDB.deleteFromHeight failed", e);
            throw new IllegalStateException("AccountDB.deleteFromHeight failed", e);
        }
    }

    public List<Map<String, Object>> selectlistTran(int height, int type, long gas) {
        try {
            String sql = "select encode(t.tx_hash::bytea,'hex') as \"tranHash\",t.from as \"fromAddress\",t.to as \"coinAddress\",t.amount as \"amount\",h.height as \"coinHeigth\",t.gas_price*? as \"fee\" \n" +
                    "from transaction t left join transaction_index i on t.tx_hash=i.tx_hash \n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and TYPE=? order by h.height";
            return tmpl.queryForList(sql, new Object[]{gas, height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Transaction> selectTran(byte[] frompublickey) {
        try {
            String sql = "select *,0 as height,0 as block_hash from transaction a where a.to=?";
            return tmpl.query(sql, new Object[]{frompublickey}, new TransactionMapper());
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Transaction> selectt() {
        String sql = "select *, 0 as height,0 as block_hash from transaction a where a.amount=50000000000 and a.type=0";
        return tmpl.query(sql, new Object[]{}, new TransactionMapper());
    }

    public List<Map<String, Object>> selectTranto(byte[] pubkeyhash) {
        try {
            String sql = "select encode(a.tx_hash::bytea,'hex') as \"tx_hash\",a.amount,h.height,encode(a.from::bytea,'hex') as \"from\",encode(a.to::bytea,'hex') as \"to\",encode(h.block_hash::bytea,'hex') as \"block_hash\",h.created_at as datetime from transaction a\n" +
                    "left join transaction_index i on a.tx_hash=i.tx_hash\n" +
                    "left join header h on i.block_hash=h.block_hash\n" +
                    "where a.type=1 and a.to=?";
            return tmpl.queryForList(sql, new Object[]{pubkeyhash});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String, Object>> selectTranfrom(byte[] pubkeyhash) {
        try {
            String sql = "select encode(a.tx_hash::bytea,'hex') as \"tx_hash\",a.amount,h.height,encode(a.from::bytea,'hex') as \"from\",encode(a.to::bytea,'hex') as \"to\",encode(h.block_hash::bytea,'hex') as \"block_hash\",h.created_at as datetime from transaction a\n" +
                    "left join transaction_index i on a.tx_hash=i.tx_hash\n" +
                    "left join header h on i.block_hash=h.block_hash\n" +
                    "where a.type=1 and a.to!=?";
            return tmpl.queryForList(sql, new Object[]{pubkeyhash});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String, Object>> selectlistHacth(int height, int type) {
        try {
            String sql = "select encode(t.tx_hash::bytea,'hex') as \"coinHash\",encode(t.to::bytea,'hex') as \"coinAddress\",t.amount as \"coinAccount\",h.height as \"blockHeight\",encode(t.payload::bytea,'hex')as payload \n" +
                    "from transaction t left join transaction_index i on t.tx_hash=i.tx_hash \n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and TYPE=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String, Object>> selectlistInterest(int height, int type) {
        try {
            String sql = "select encode(t.tx_hash::bytea,'hex') as \"tranHash\",t.to as \"coinAddress\",t.amount as \"amount\",h.height as \"coinHeigth\",encode(t.payload::bytea,'hex') as \"coinHash\"\n" +
                    "from transaction t left join transaction_index i on t.tx_hash=i.tx_hash \n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and TYPE=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String, Object>> selectlistShare(int height, int type) {
        try {
            String sql = "select encode(t.tx_hash::bytea,'hex') as \"coinHash\",t.to as \"coinAddress\",t.amount as \"amount\",h.height as \"coinHeigth\",encode(r.tx_hash::bytea,'hex') as \"tranHash\",\n" +
                    "r.to as \"inviteAddress\"\n" +
                    "from transaction t \n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash \n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "left join transaction r on t.payload=r.tx_hash\n" +
                    "where  h.height=? and t.type=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String, Object>> selectlistCost(int height, int type) {
        try {
            String sql = "select encode(t.to::bytea,'hex') as \"coinAddress\",t.amount as \"amount\",encode(t.tx_hash::bytea,'hex') as \"tranHash\",h.height as \"coinHeigth\",encode(t.payload::bytea,'hex') as \"tradeHash\" \n" +
                    "from transaction t\n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash\n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and t.type=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String,Object>> selectlistVote(int height, int type) {
        try{
            String sql = "select encode(t.to::bytea,'hex') as \"toAddress\",t.amount as \"amount\",encode(t.tx_hash::bytea,'hex') as \"coinHash\",h.height as \"coinHeigth\",encode(t.from::bytea,'hex') as \"coinAddress\" \n" +
                    "from transaction t\n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash\n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and t.type=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String,Object>> selectlistCancelVote(int height, int type) {
        try{
            String sql = "select encode(t.to::bytea,'hex') as \"toAddress\",t.amount as \"amount\",encode(t.tx_hash::bytea,'hex') as \"coinHash\",h.height as \"coinHeigth\",encode(t.from::bytea,'hex') as \"coinAddress\",encode(t.payload::bytea,'hex') as \"tradeHash\"\n" +
                    "from transaction t\n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash\n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and t.type=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String,Object>> selectlistMortgage(int height, int type) {
        try{
            String sql = "select encode(t.to::bytea,'hex') as \"coinAddress\",t.amount as \"amount\",encode(t.tx_hash::bytea,'hex') as \"coinHash\",h.height as \"coinHeigth\"\n" +
                    "from transaction t\n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash\n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and t.type=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public List<Map<String,Object>> selectlistCancelMortgage(int height, int type) {
        try{
            String sql = "select encode(t.to::bytea,'hex') as \"coinAddress\",t.amount as \"amount\",encode(t.tx_hash::bytea,'hex') as \"coinHash\",h.height as \"coinHeigth\",encode(t.payload::bytea,'hex') as \"tradeHash\"\n" +
                    "from transaction t\n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash\n" +
                    "left join header h on h.block_hash=i.block_hash\n" +
                    "where  h.height=? and t.type=? ";
            return tmpl.queryForList(sql, new Object[]{height, type});
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return null;
        }
    }

    public boolean hasExitVote(byte[] tranbyte) {
        try {
            String sql = "select count(*) from transaction t where t.payload=? and t.type=13";
            int count = tmpl.queryForObject(sql, new Object[]{tranbyte}, Integer.class);
            return count == 1 ? false : true;
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return false;
        }
    }

    public boolean hasExitMortgage(byte[] tranbyte) {
        try {
            String sql = "select count(*) from transaction t where t.payload=? and t.type=15";
            int count = tmpl.queryForObject(sql, new Object[]{tranbyte}, Integer.class);
            return count == 1 ? false : true;
        } catch (RuntimeException e) {
            logger.error("AccountDB.{} failed: {}", e, e.getMessage());
            return false;
        }
    }

    public List<Map<String, Object>> getTranList(int height, int type) {
        if (type == 100) {//全部
            String sql = "select encode(h.block_hash,'hex') as block_hash,h.height,t.version,encode(t.tx_hash,'hex') as tx_hash,t.type,t.nonce,encode(t.from,'hex') as from,t.gas_price,t.amount,encode(t.payload,'hex') as payload,\n" +
                    "encode(t.signature,'hex') as signature,encode(t.to,'hex') as to from transaction t \n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash  \n" +
                    "left join header h on i.block_hash=h.block_hash\n" +
                    "where h.height=?";
            return tmpl.queryForList(sql, new Object[]{height});
        } else {
            String sql = "select encode(h.block_hash,'hex') as block_hash,h.height,t.version,encode(t.tx_hash,'hex') as tx_hash,t.type,t.nonce,encode(t.from,'hex') as from,t.gas_price,t.amount,encode(t.payload,'hex') as payload,\n" +
                    "encode(t.signature,'hex') as signature,encode(t.to,'hex') as to from transaction t \n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash  \n" +
                    "left join header h on i.block_hash=h.block_hash\n" +
                    "where h.height=? and t.type=?";
            return tmpl.queryForList(sql, new Object[]{height, type});
        }

    }

    public List<Map<String, Object>> getTranBlockList(byte[] blockhash, int type) {
        if (type == 100) {//全部
            String sql = "select encode(h.block_hash,'hex') as block_hash,h.height,t.version,encode(t.tx_hash,'hex') as tx_hash,t.type,t.nonce,encode(t.from,'hex') as from,\n" +
                    "t.gas_price,t.amount,encode(t.payload,'hex') as payload,\n" +
                    "encode(t.signature,'hex') as signature,encode(t.to,'hex') as to from transaction t \n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash \n" +
                    "left join header h on i.block_hash=h.block_hash\n" +
                    "where h.block_hash=?";
            return tmpl.queryForList(sql, new Object[]{blockhash});
        } else {
            String sql = "select encode(h.block_hash,'hex') as block_hash,h.height,t.version,encode(t.tx_hash,'hex') as tx_hash,t.type,t.nonce,encode(t.from,'hex') as from,\n" +
                    "t.gas_price,t.amount,encode(t.payload,'hex') as payload,\n" +
                    "encode(t.signature,'hex') as signature,encode(t.to,'hex') as to from transaction t \n" +
                    "left join transaction_index i on t.tx_hash=i.tx_hash \n" +
                    "left join header h on i.block_hash=h.block_hash\n" +
                    "where h.block_hash=? and type=?";
            return tmpl.queryForList(sql, new Object[]{blockhash, type});
        }
    }
}