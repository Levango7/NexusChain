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

package org.nexus.core.incubator;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class IncubatorDB {

    private static final Logger log = LoggerFactory.getLogger(IncubatorDB.class);

    @Autowired
    private JdbcTemplate tmpl;

    public int count() {
        try {
            String sql = "select count(*) from incubator_state";
            return tmpl.queryForObject(sql, Integer.class);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /*public Incubator selectIncubator(byte[] tx){
        try{
            String sql="select * from incubator_state s where s.txid_issue=? and s.height=(\n" +
                    "select max(i.height) from incubator_state i where i.txid_issue=?) ";
            return tmpl.queryForObject(sql,new Object[] { tx,tx },new IncubatorRowMapper());
        }catch (RuntimeException e){
            return null;
        }
    }*/

    public Incubator selectIncubator(byte[] tx) {
        try {
            String sql = "select * from incubator_state s where s.txid_issue=? order by s.height desc limit 1";
            return tmpl.queryForObject(sql, new Object[]{tx}, new IncubatorRowMapper());
        } catch (RuntimeException e) {
            return null;
        }
    }

    public List<Incubator> selectList(byte[] pubkeyhash){
        try {
            String sql = "select s.* from incubator_state s left join (\n" +
                    "select i.txid_issue,max(i.height) as height from incubator_state i where i.pubkeyhash=? and i.cost>=0 group by i.txid_issue) aa\n" +
                    "on s.txid_issue=aa.txid_issue where s.height=aa.height";
            return tmpl.query(sql, new Object[]{pubkeyhash}, new IncubatorRowMapper());
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    public List<Incubator> selectShareList(byte[] pubkeyhash){
        try {
            String sql = "select s.* from incubator_state s left join (\n" +
                    "select i.txid_issue,max(i.height) as height from incubator_state i where i.share_pubkeyhash=? and i.share_amount>=0 group by i.txid_issue) aa\n" +
                    "on s.txid_issue=aa.txid_issue where s.height=aa.height";
            return tmpl.query(sql, new Object[]{pubkeyhash}, new IncubatorRowMapper());
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    public int insertIncubator(Incubator incubator) {
        try {
            String sql = "insert into incubator_state VALUES(?,?,?,?,?,?,?,?,?,?)";
            return tmpl.update(sql, new Object[]{incubator.getId(), incubator.getShare_pubkeyhash(), incubator.getPubkeyhash(), incubator.getTxid_issue(), incubator.getHeight(), incubator.getCost(), incubator.getInterest_amount(), incubator.getShare_pubkeyhash(), incubator.getLast_blockheight_interest(), incubator.getLast_blockheight_share()});
        } catch (RuntimeException e) {
            log.error("IncubatorDB: uncaught exception", e);
            return 0;
        }
    }

    public int[] insertIncubatorList(List<Object[]> Object) {
        try {
            String sql = "insert into incubator_state(id,share_pubkeyhash,pubkeyhash,txid_issue,height,cost,interest_amount,share_amount,last_blockheight_interest,last_blockheight_share) VALUES(?,?,?,?,?,?,?,?,?,?) on conflict do nothing";
            return tmpl.batchUpdate(sql, Object);
        } catch (RuntimeException e) {
            // 状态重放与账户写共用事务；吞掉异常会让账户半提交而调用方仍以为成功。
            log.error("IncubatorDB.insertIncubatorList failed", e);
            throw new IllegalStateException("IncubatorDB.insertIncubatorList failed", e);
        }
    }

    /**
     * 回滚支持（PLAN-014 Phase 2）：删除指定高度及以上的孵化状态行。
     *
     * @param height 起始高度（含）
     * @return 删除行数
     */
    public int deleteFromHeight(long height) {
        try {
            String sql = "delete from incubator_state where height >= ?";
            return tmpl.update(sql, new Object[]{height});
        } catch (RuntimeException e) {
            log.error("IncubatorDB.deleteFromHeight failed", e);
            throw new IllegalStateException("IncubatorDB.deleteFromHeight failed", e);
        }
    }

    public class IncubatorRowMapper implements RowMapper<Incubator> {
        @Override
        public Incubator mapRow(ResultSet resultSet, int i) throws SQLException {
            Incubator incubator = new Incubator();
            //需要映射的字段
            incubator.setShare_pubkeyhash(resultSet.getBytes("share_pubkeyhash"));
            incubator.setPubkeyhash(resultSet.getBytes("pubkeyhash"));
            incubator.setTxid_issue(resultSet.getBytes("txid_issue"));
            incubator.setHeight(resultSet.getInt("height"));
            incubator.setCost(resultSet.getLong("cost"));
            incubator.setInterest_amount(resultSet.getLong("interest_amount"));
            incubator.setShare_amount(resultSet.getLong("share_amount"));
            incubator.setLast_blockheight_interest(resultSet.getInt("last_blockheight_interest"));
            incubator.setLast_blockheight_share(resultSet.getInt("last_blockheight_share"));
            return incubator;
        }
    }


}