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

package org.nexus.service.Impl;

// TD-07（tech-debt-audit）：由 net.sf.json-lib 迁移至 Jackson 树模型（ObjectNode）。
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.nexus.keystore.util.JsonUtils;
import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.math3.fraction.BigFraction;
import org.nexus.ApiResult.APIResult;
import org.nexus.command.Configuration;
import org.nexus.core.Block;
import org.nexus.core.NexusChainBlockChain;
import org.nexus.core.incubator.Incubator;
import org.nexus.core.incubator.IncubatorDB;
import org.nexus.core.incubator.RateTable;
import org.nexus.db.AccountState;
import org.nexus.db.StateDB;
import org.nexus.encoding.BigEndian;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.nexus.keystore.wallet.KeystoreAction;
import org.nexus.protobuf.tcp.command.HatchModel;
import org.nexus.service.HatchService;
import org.nexus.core.account.AccountDB;
import org.nexus.core.account.Transaction;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.*;

import static java.util.stream.Collectors.toList;

@Service
public class HatchServiceImpl implements HatchService {

    private static final Logger log = LoggerFactory.getLogger(HatchServiceImpl.class);

    @Autowired
    AccountDB accountDB;

    @Autowired
    IncubatorDB incubatorDB;

    @Autowired
    NexusChainBlockChain nexusBlockChain;

    @Autowired
    RateTable rateTable;

    @Autowired
    Configuration configuration;

    @Autowired
    StateDB stateDB;

    @Override
    public Object getBalance(String pubkeyhash) {
        try {
            byte[] pubkey = Hex.decodeHex(pubkeyhash.toCharArray());
            long balance = accountDB.getBalance(pubkey);
            return APIResult.newFailResult(2000, "SUCCESS", balance);
        } catch (DecoderException e) {
            log.error("getBalance failed: pubkeyhash={}", pubkeyhash, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getNonce(String pubkeyhash) {
        try {
            byte[] pubkey = Hex.decodeHex(pubkeyhash.toCharArray());
            Block block = stateDB.getBestBlock();
            AccountState accountState = stateDB.getAccount(block.getHash(), pubkey);
            long nonce = accountState.getAccount().getNonce();
            return APIResult.newFailResult(2000, "SUCCESS", nonce);
        } catch (DecoderException e) {
            log.error("getNonce failed: pubkeyhash={}", pubkeyhash, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getTransfer(int height) {
        List<Map<String, Object>> list = accountDB.selectlistTran(height, 1, Transaction.GAS_TABLE[1]);
        List<Object> jsonArray = new ArrayList<>();
        for (Map<String, Object> map : list) {
            byte[] from = (byte[]) map.get("fromAddress");
            byte[] to = (byte[]) map.get("coinAddress");
            map.put("fromAddress", KeystoreAction.pubkeyHashToAddress(RipemdUtility.ripemd160(SHA3Utility.keccak256(from)), (byte) 0x00));
            map.put("coinAddress", KeystoreAction.pubkeyHashToAddress(to, (byte) 0x00));
            jsonArray.add(map);
        }
        return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
    }

    @Override
    public Object getHatch(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistHacth(height, 9);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                ObjectNode json = JsonUtils.MAPPER.valueToTree(map);
                String to = json.get("coinAddress").asText();
                byte[] tohash = Hex.decodeHex(to.toCharArray());
                String payload = json.get("payload").asText();
                byte[] payloadbyte = Hex.decodeHex(payload);
                HatchModel.Payload payloadproto = HatchModel.Payload.parseFrom(payloadbyte);
                int days = payloadproto.getType();
                String sharpubkeyhex = payloadproto.getSharePubkeyHash();
                String sharpubkey = "";
                if (sharpubkeyhex != null && sharpubkeyhex != "") {
                    byte[] sharepubkeyhash = Hex.decodeHex(sharpubkeyhex.toCharArray());
                    sharpubkey = KeystoreAction.pubkeyHashToAddress(sharepubkeyhash, (byte) 0x00);
                }
                json.put("coinAddress", KeystoreAction.pubkeyHashToAddress(tohash, (byte) 0x00));
                json.put("blockType", days);
                json.put("inviteAddress", sharpubkey);
                json.remove("payload");
                jsonArray.add(json);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getHatch failed: height={}", height, e);
            return APIResult.newFailResult(5000, "ERROR");
        }
    }

    @Override
    public Object getInterest(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistInterest(height, 10);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                byte[] to = (byte[]) map.get("coinAddress");
                map.put("coinAddress", KeystoreAction.pubkeyHashToAddress(to, (byte) 0x00));
                //分享者
                String tranhex = map.get("coinHash").toString();
                byte[] tranhash = Hex.decodeHex(tranhex.toCharArray());
                Incubator incubator = incubatorDB.selectIncubator(tranhash);
                if (incubator != null) {
                    byte[] share = incubator.getShare_pubkeyhash();
                    if (share != null && share.length > 0) {
                        map.put("inviteAddress", KeystoreAction.pubkeyHashToAddress(share, (byte) 0x00));
                    } else {
                        map.put("inviteAddress", "");
                    }
                } else {
                    return APIResult.newFailResult(5000, "Error in incubation state acquisition");
                }
                jsonArray.add(map);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getInterest failed: height={}", height, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getShare(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistShare(height, 11);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                byte[] to = (byte[]) map.get("coinAddress");
                byte[] invite = (byte[]) map.get("inviteAddress");
                map.put("coinAddress", KeystoreAction.pubkeyHashToAddress(to, (byte) 0x00));
                map.put("inviteAddress", KeystoreAction.pubkeyHashToAddress(invite, (byte) 0x00));
                jsonArray.add(map);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getShare failed: height={}", height, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getCost(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistCost(height, 12);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                String coinAddress = map.get("coinAddress").toString();
                byte[] pubkeyhash = Hex.decodeHex(coinAddress.toCharArray());
                map.put("coinAddress", KeystoreAction.pubkeyHashToAddress(pubkeyhash, (byte) 0x00));
                jsonArray.add(map);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getCost failed: height={}", height, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getVote(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistVote(height, 2);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                String coinAddress = map.get("coinAddress").toString();
                byte[] frompubkey = Hex.decodeHex(coinAddress.toCharArray());
                map.put("coinAddress", KeystoreAction.pubkeyToAddress(frompubkey, (byte) 0x00));
                String toAddress=map.get("toAddress").toString();
                byte[] topubhash=Hex.decodeHex(toAddress.toCharArray());
                map.put("toAddress", KeystoreAction.pubkeyHashToAddress(topubhash, (byte) 0x00));
                jsonArray.add(map);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getVote failed: height={}", height, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getCancelVote(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistCancelVote(height, 13);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                String coinAddress = map.get("coinAddress").toString();
                byte[] frompubkey = Hex.decodeHex(coinAddress.toCharArray());
                map.put("coinAddress", KeystoreAction.pubkeyToAddress(frompubkey, (byte) 0x00));
                String toAddress=map.get("toAddress").toString();
                byte[] topubhash=Hex.decodeHex(toAddress.toCharArray());
                map.put("toAddress", KeystoreAction.pubkeyHashToAddress(topubhash, (byte) 0x00));
                jsonArray.add(map);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getCancelVote failed: height={}", height, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getMortgage(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistMortgage(height, 14);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                String toAddress=map.get("coinAddress").toString();
                byte[] topubhash=Hex.decodeHex(toAddress.toCharArray());
                map.put("coinAddress", KeystoreAction.pubkeyHashToAddress(topubhash, (byte) 0x00));
                jsonArray.add(map);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getMortgage failed: height={}", height, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getCancelMortgage(int height) {
        try {
            List<Map<String, Object>> list = accountDB.selectlistCancelMortgage(height, 15);
            List<Object> jsonArray = new ArrayList<>();
            for (Map<String, Object> map : list) {
                String toAddress=map.get("coinAddress").toString();
                byte[] topubhash=Hex.decodeHex(toAddress.toCharArray());
                map.put("coinAddress", KeystoreAction.pubkeyHashToAddress(topubhash, (byte) 0x00));
                jsonArray.add(map);
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonArray);
        } catch (Exception e) {
            log.error("getCancelMortgage failed: height={}", height, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getNowInterest(String tranhash) {
        try {
            byte[] trhash = Hex.decodeHex(tranhash.toCharArray());
            //查询当前孵化记录
            Incubator incubator = incubatorDB.selectIncubator(trhash);
            if (incubator == null) {
                return APIResult.newFailResult(5000, "Error in incubation state acquisition");
            }
            if (incubator.getInterest_amount() == 0 || incubator.getCost() == 0) {
                return APIResult.newFailResult(3000, "There is no interest to be paid");
            }
            //孵化事务
            Transaction transaction = nexusBlockChain.getTransaction(trhash);
            if (transaction == null) {
                return APIResult.newFailResult(5000, "Transaction unavailable. Check transaction hash");
            }
            HatchModel.Payload payloadproto = HatchModel.Payload.parseFrom(transaction.payload);
            int days = payloadproto.getType();
            String nowrate = rateTable.selectrate(transaction.height, days);
            //当前最高高度
            long maxhieght = nexusBlockChain.getCurrentTotalWeight();
            long differheight = maxhieght - incubator.getLast_blockheight_interest();
            int differdays = (int) (differheight / configuration.getDay_count(maxhieght));
            if (differdays == 0) {
                return APIResult.newFailResult(5000, "Interest less than one day");
            }
            BigDecimal aount = new BigDecimal(transaction.amount);
            BigDecimal nowratebig = new BigDecimal(nowrate);
            BigDecimal dayrate = aount.multiply(nowratebig);
            long dayratelong = dayrate.longValue();
            ObjectNode jsonObject = JsonUtils.createObjectNode();
            //判断利息金额小于每天利息
            if (incubator.getInterest_amount() < dayrate.longValue()) {
                jsonObject.put("dueinAmount", incubator.getInterest_amount());
                jsonObject.put("capitalAmount", incubator.getInterest_amount());
            } else {
                long muls = (long) (incubator.getInterest_amount() % dayrate.longValue());
                if (muls != 0) {
                    long syamount = muls;
                    jsonObject.put("dueinAmount", syamount);
                    jsonObject.put("capitalAmount", incubator.getInterest_amount());
                } else {
                    int maxdays = (int) (incubator.getInterest_amount() / dayrate.longValue());
                    long lastdays = 0;
                    if (maxdays > differdays) {
                        lastdays = differdays;
                    } else {
                        lastdays = maxdays;
                    }
                    //当前可获取利息
                    BigDecimal lastdaysbig = BigDecimal.valueOf(lastdays);
                    BigDecimal dayrtebig = BigDecimal.valueOf(dayratelong);
                    long interset = dayrtebig.multiply(lastdaysbig).longValue();
                    jsonObject.put("dueinAmount", interset);
                    jsonObject.put("capitalAmount", incubator.getInterest_amount());
                }
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonObject);
        } catch (Exception e) {
            log.error("getNowInterest failed: tranhash={}", tranhash, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getNowShare(String tranhash) {
        try {
            byte[] trhash = Hex.decodeHex(tranhash.toCharArray());
            //查询当前孵化记录
            Incubator incubator = incubatorDB.selectIncubator(trhash);
            if (incubator == null) {
                return APIResult.newFailResult(5000, "Error in incubation state acquisition");
            }
            if (incubator.getShare_amount() == 0) {
                return APIResult.newFailResult(3000, "There is no share to be paid");
            }
            //孵化事务
            Transaction transaction = nexusBlockChain.getTransaction(trhash);
            if (transaction == null) {
                return APIResult.newFailResult(5000, "Transaction unavailable. Check transaction hash");
            }
            HatchModel.Payload payloadproto = HatchModel.Payload.parseFrom(transaction.payload);
            int days = payloadproto.getType();
            String nowrate = rateTable.selectrate(transaction.height, days);
            //当前最高高度
            long maxhieght = nexusBlockChain.getCurrentTotalWeight();
            long differheight = maxhieght - incubator.getLast_blockheight_share();
            int differdays = (int) (differheight / configuration.getDay_count(maxhieght));
            if (differdays == 0) {
                return APIResult.newFailResult(5000, "Interest less than one day");
            }
            BigDecimal aount = new BigDecimal(transaction.amount);
            BigDecimal nowratebig = new BigDecimal(nowrate);
            BigDecimal lv = BigDecimal.valueOf(0.1);
            BigDecimal nowlv = aount.multiply(nowratebig);
            BigDecimal dayrate = nowlv.multiply(lv);
            long dayrates = dayrate.longValue();
            ObjectNode jsonObject = JsonUtils.createObjectNode();
            //判断分享金额小于每天可提取的
            if (incubator.getShare_amount() < dayrate.longValue()) {
                jsonObject.put("dueinAmount", incubator.getShare_amount());
                jsonObject.put("capitalAmount", incubator.getShare_amount());
            } else {
                long muls = (long) (incubator.getShare_amount() % dayrate.longValue());
                if (muls != 0) {
                    long syamount = muls;
                    jsonObject.put("dueinAmount", syamount);
                    jsonObject.put("capitalAmount", incubator.getShare_amount());
                } else {
                    int maxdays = (int) (incubator.getShare_amount() / dayrate.longValue());
                    long lastdays = 0;
                    if (maxdays > differdays) {
                        lastdays = differdays;
                    } else {
                        lastdays = maxdays;
                    }
                    //当前可获取分享
                    BigDecimal lastdaysbig = BigDecimal.valueOf(lastdays);
                    BigDecimal dayratesbig = BigDecimal.valueOf(dayrates);
                    long share = dayratesbig.multiply(lastdaysbig).longValue();
                    jsonObject.put("dueinAmount", share);
                    jsonObject.put("capitalAmount", incubator.getShare_amount());
                }
            }
            return APIResult.newFailResult(2000, "SUCCESS", jsonObject);
        } catch (Exception e) {
            log.error("getNowShare failed: tranhash={}", tranhash, e);
            return APIResult.newFailResult(5000, "Exception error");
        }
    }

    @Override
    public Object getTxrecordFromAddress(String address) {
        try {
            if (KeystoreAction.verifyAddress(address) == 0) {
                byte[] pubkeyhash = KeystoreAction.addressToPubkeyHash(address);
                List<Map<String, Object>> list = new ArrayList<>();
                List<Map<String, Object>> tolist = accountDB.selectTranto(pubkeyhash);
                for (Map<String, Object> to : tolist) {
                    Map<String, Object> maps = to;
                    String from = maps.get("from").toString();
                    String fromaddress = KeystoreAction.pubkeyToAddress(Hex.decodeHex(from.toCharArray()), (byte) 0x00);
                    maps.put("from", fromaddress);
                    String topubkeyhash = maps.get("to").toString();
                    String toaddress = KeystoreAction.pubkeyHashToAddress(Hex.decodeHex(topubkeyhash.toCharArray()), (byte) 0x00);
                    maps.put("to", toaddress);
                    long time = Long.valueOf(maps.get("datetime").toString());
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                    Date dates = new Date(time * 1000);
                    String date = sdf.format(dates);
                    maps.put("datetime", date);
                    maps.put("type", "+");
                    list.add(maps);
                }
                List<Map<String, Object>> fromlist = accountDB.selectTranfrom(pubkeyhash);
                for (Map<String, Object> from : fromlist) {
                    Map<String, Object> maps = from;
                    String froms = maps.get("from").toString();
                    byte[] frompubhash = RipemdUtility.ripemd160(SHA3Utility.keccak256(Hex.decodeHex(froms.toCharArray())));
                    if (Arrays.equals(frompubhash, pubkeyhash)) {
                        String fromaddress = KeystoreAction.pubkeyHashToAddress(frompubhash, (byte) 0x00);
                        maps.put("from", fromaddress);
                        String topubkeyhash = maps.get("to").toString();
                        String toaddress = KeystoreAction.pubkeyHashToAddress(Hex.decodeHex(topubkeyhash.toCharArray()), (byte) 0x00);
                        maps.put("to", toaddress);
                        long time = Long.valueOf(maps.get("datetime").toString());
                        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                        Date dates = new Date(time * 1000);
                        String date = sdf.format(dates);
                        maps.put("datetime", date);
                        maps.put("type", "-");
                        list.add(maps);
                    }
                }
                list=list.stream().sorted((p1, p2) -> Integer.valueOf(p1.get("height").toString()) - Integer.valueOf(p2.get("height").toString()))
                        .collect(toList());
                return APIResult.newFailResult(2000, "SUCCESS", list);
            } else {
                return APIResult.newFailResult(5000, "Address check error");
            }
        } catch (DecoderException e) {
            return APIResult.newFailResult(5000, "Exception error");
        }
    }
}
