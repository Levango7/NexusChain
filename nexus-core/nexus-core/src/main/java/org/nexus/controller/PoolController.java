package org.nexus.controller;

// TD-07/TD-08（tech-debt-audit）：由 net.sf.json-lib 迁移至 Jackson 树模型
// （ObjectNode/ArrayNode），序列化输出语义保持不变。
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.nexus.keystore.util.JsonUtils;
import org.apache.commons.codec.DecoderException;
import org.apache.commons.codec.binary.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.nexus.ApiResult.APIResult;
import org.nexus.core.TransactionPool;
import org.nexus.core.account.Transaction;
import org.nexus.keystore.crypto.RipemdUtility;
import org.nexus.keystore.crypto.SHA3Utility;
import org.nexus.keystore.wallet.KeystoreAction;
import org.nexus.pool.AdoptTransPool;
import org.nexus.pool.PendingNonce;
import org.nexus.pool.PeningTransPool;
import org.nexus.pool.TransPool;

import java.text.SimpleDateFormat;
import java.util.*;

@RestController
public class PoolController {

    private static final Logger logger = LoggerFactory.getLogger(PoolController.class);

    /**
     * Configurable SHA3-256 verifier for the legacy pool-management token.
     * A public digest is not the original credential; external configuration enables rotation.
     * Missing or malformed configuration disables these management operations.
     */
    @Value("${nexus.pool.admin-token-sha3:}")
    private String adminTokenSha3;

    private boolean isPoolAdminToken(String tokenHash) {
        if (adminTokenSha3 == null || !adminTokenSha3.trim().matches("[0-9a-fA-F]{64}")) {
            logger.warn("Pool management rejected: token verifier is missing or malformed");
            return false;
        }
        if (tokenHash == null || tokenHash.isBlank()) {
            return false;
        }
        try {
            byte[] expected = Hex.decodeHex(adminTokenSha3.trim());
            byte[] actual = SHA3Utility.sha3256(Hex.decodeHex(tokenHash));
            return java.security.MessageDigest.isEqual(expected, actual);
        } catch (DecoderException e) {
            return false;
        }
    }

    @Autowired
    TransactionPool transactionPool;

    @Autowired
    AdoptTransPool adoptTransPool;

    @Autowired
    PeningTransPool peningTransPool;

    @RequestMapping(value="/getPoolAddress",method = RequestMethod.GET)
    public Object getPoolAddress(@RequestParam("address") String address){
        ArrayNode jsonArray = JsonUtils.MAPPER.createArrayNode();
        int check=KeystoreAction.verifyAddress(address);
        if(check==0){
            byte[] pubkeyhash=KeystoreAction.addressToPubkeyHash(address);
            List<TransPool> adoptpool=adoptTransPool.getAllFrom(Hex.encodeHexString(pubkeyhash));
            for(TransPool transPool:adoptpool){
                Transaction transaction=transPool.getTransaction();
                ObjectNode json = JsonUtils.createObjectNode();
                json.put("pool","AdoptTransPool");
                json.put("traninfo",Hex.encodeHexString(transaction.toRPCBytes()));
                json.put("tranhash",Hex.encodeHexString(transaction.getHash()));
                json.put("type",transaction.type);
                json.put("nonce",transaction.nonce);
                json.put("fromhash", Hex.encodeHexString(RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from))));
                json.put("amount",transaction.amount);
                json.put("fee",transaction.getFee());
                json.put("to",Hex.encodeHexString(transaction.to));
                if(transaction.payload==null){
                    json.putNull("payload");
                }else{
                    json.put("payload",Hex.encodeHexString(transaction.payload));
                }
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                Date date = new Date(transPool.getDatetime());
                json.put("datatime",sdf.format(date));
                jsonArray.add(json);
            }
            List<TransPool> pendingpool=peningTransPool.getAllFrom(Hex.encodeHexString(pubkeyhash));
            for(TransPool transPool:pendingpool){
                Transaction transaction=transPool.getTransaction();
                ObjectNode json = JsonUtils.createObjectNode();
                json.put("pool","PendingTransPool");
                json.put("traninfo",Hex.encodeHexString(transaction.toRPCBytes()));
                json.put("tranhash",Hex.encodeHexString(transaction.getHash()));
                json.put("type",transaction.type);
                json.put("nonce",transaction.nonce);
                json.put("fromhash", Hex.encodeHexString(RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from))));
                json.put("amount",transaction.amount);
                json.put("fee",transaction.getFee());
                json.put("to",Hex.encodeHexString(transaction.to));
                if(transaction.payload==null){
                    json.putNull("payload");
                }else{
                    json.put("payload",Hex.encodeHexString(transaction.payload));
                }
                json.put("state",transPool.getState());
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                Date date = new Date(transPool.getDatetime());
                json.put("datatime",sdf.format(date));
                json.put("height",transPool.getHeight());
                jsonArray.add(json);
            }
            List<ObjectNode> jsonValues = new ArrayList<ObjectNode>();
            for (int i = 0; i < jsonArray.size(); i++) {
                jsonValues.add((ObjectNode) jsonArray.get(i));
            }
            Collections.sort(jsonValues, new Comparator<ObjectNode>() {
                @Override
                public int compare(ObjectNode o1, ObjectNode o2) {
                    long nonce1=o1.get("nonce").asLong();
                    long nonce2=o2.get("nonce").asLong();
                    return (int)(nonce1-nonce2);
                }
            });
            // 保持原 json-lib 逻辑：先整体字符串化再解析回 JSON 数组（行为等价的深拷贝）
            ArrayNode jsonArray1=(ArrayNode) JsonUtils.readTree(jsonValues.toString());
            return APIResult.newFailResult(2000,"SUCCESS",jsonArray1);
        }else{
            return APIResult.newFailResult(5000,"Address check error");
        }
    }

    @RequestMapping(value="/getPoolTranhash",method = RequestMethod.GET)
    public Object getPoolTranhash(@RequestParam("tranhash") String tranhash){
        try {
            if(tranhash!=null && !tranhash.equals("")){
                byte[] txhash=Hex.decodeHex(tranhash.toCharArray());
                TransPool adoptpool=adoptTransPool.getPoolTranHash(txhash);
                if(adoptpool!=null){
                    Transaction transaction=adoptpool.getTransaction();
                    ObjectNode json = JsonUtils.createObjectNode();
                    json.put("pool","AdoptTransPool");
                    json.put("traninfo",Hex.encodeHexString(transaction.toRPCBytes()));
                    json.put("tranhash",Hex.encodeHexString(transaction.getHash()));
                    json.put("type",transaction.type);
                    json.put("nonce",transaction.nonce);
                    json.put("fromhash", Hex.encodeHexString(RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from))));
                    json.put("amount",transaction.amount);
                    json.put("fee",transaction.getFee());
                    json.put("to",Hex.encodeHexString(transaction.to));
                    if(transaction.payload==null){
                        json.putNull("payload");
                    }else{
                        json.put("payload",Hex.encodeHexString(transaction.payload));
                    }
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                    Date date = new Date(adoptpool.getDatetime());
                    json.put("datatime",sdf.format(date));
                    return APIResult.newFailResult(2000,"SUCCESS",json);
                }
                TransPool pendingpool=peningTransPool.getPoolTranHash(txhash);
                if(pendingpool!=null){
                    Transaction transaction=pendingpool.getTransaction();
                    ObjectNode json = JsonUtils.createObjectNode();
                    json.put("pool","PendingTransPool");
                    json.put("traninfo",Hex.encodeHexString(transaction.toRPCBytes()));
                    json.put("tranhash",Hex.encodeHexString(transaction.getHash()));
                    json.put("type",transaction.type);
                    json.put("nonce",transaction.nonce);
                    json.put("fromhash", Hex.encodeHexString(RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from))));
                    json.put("amount",transaction.amount);
                    json.put("fee",transaction.getFee());
                    json.put("to",Hex.encodeHexString(transaction.to));
                    if(transaction.payload==null){
                        json.putNull("payload");
                    }else{
                        json.put("payload",Hex.encodeHexString(transaction.payload));
                    }
                    json.put("state",pendingpool.getState());
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                    Date date = new Date(pendingpool.getDatetime());
                    json.put("datatime",sdf.format(date));
                    json.put("height",pendingpool.getHeight());
                    return APIResult.newFailResult(2000,"SUCCESS",json);
                }
                return APIResult.newFailResult(2000,"Not in memory pool");
            }else{
                return APIResult.newFailResult(5000,"The parameter address cannot be empty or null");
            }
        } catch (DecoderException e) {
            return APIResult.newFailResult(5000,"Exception error");
        }
    }

    @RequestMapping(value="/getPoolCount",method = RequestMethod.GET)
    public Object getPoolCount(){
        int adoptcount=adoptTransPool.getAllFull().size();
        List<TransPool> pengdingcount=peningTransPool.getAllnostate();
        int pengcount=pengdingcount.size();
        ObjectNode json = JsonUtils.createObjectNode();
        json.put("adoptcount",adoptcount);
        json.put("pengcount",pengcount);
        return APIResult.newFailResult(2000,"SUCCESS",json);
    }

    @RequestMapping(value="/getPoolInfo",method = RequestMethod.GET)
    public Object getPoolInfo(){
        ObjectNode json = JsonUtils.createObjectNode();
        json.put("QueuePool", PoolJson(adoptTransPool.getAllFull(),0));
        json.put("PendPool",PoolJson(peningTransPool.getAll(),1));
        return APIResult.newFailResult(2000,"SUCCESS",json);
    }

    @RequestMapping(value="/getPtNonce",method = RequestMethod.GET)
    public Object getPtNonce(@RequestParam("address") String address){
        try{
            byte[] pubkeyhash=KeystoreAction.addressToPubkeyHash(address);
            PendingNonce pendingNonce=peningTransPool.findptnonce(Hex.encodeHexString(pubkeyhash));
            return APIResult.newFailResult(2000,"SUCCESS",pendingNonce);
        }catch (RuntimeException e){
            return APIResult.newFailResult(5000,"Address error");
        }
    }

    @RequestMapping(value="/deletePendpool",method = RequestMethod.POST)
    public Object deletePendpool(@RequestParam("tokenhash") String tokenhash,
                                 @RequestParam("txhash") String txhash){
        try {
            if(!isPoolAdminToken(tokenhash)){
                return APIResult.newFailResult(5000,"Token check but");
            }
            TransPool transPool=peningTransPool.getPoolTranHash(Hex.decodeHex(txhash.toCharArray()));
            if(transPool!=null){
                Transaction transaction=transPool.getTransaction();
                String fromhash=Hex.encodeHexString(RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from)));
                peningTransPool.removeOne(fromhash,transaction.nonce);
                return APIResult.newFailResult(2000,"SUCCESS");
            }else{
                return  APIResult.newFailResult(5000,"Transaction hash query not found");
            }
        } catch (DecoderException e) {
            return APIResult.newFailResult(5000,"Token conversions are problematic 16");
        }
    }

    @RequestMapping(value="/updatePtNonce",method = RequestMethod.POST)
    public Object updatePtNonce(@RequestParam("tokenhash") String tokenhash, @RequestParam("address") String address,
                                @RequestParam("nonce") long nonce, @RequestParam("state") int state){
        try{
            if(!isPoolAdminToken(tokenhash)){
                return APIResult.newFailResult(5000,"Token check but");
            }
            byte[] pubkeyhash=KeystoreAction.addressToPubkeyHash(address);
            PendingNonce pendingNonce=new PendingNonce(nonce,state);
            peningTransPool.updatePtNone(Hex.encodeHexString(pubkeyhash),pendingNonce);
            return APIResult.newFailResult(2000,"SUCCESS");
        }catch (RuntimeException e){
            return APIResult.newFailResult(5000,"Address error");
        }
    }

    public static ArrayNode PoolJson(List<TransPool> pool,int state){
        ArrayNode jsonArray = JsonUtils.MAPPER.createArrayNode();
        String type="AdoptTransPool";
        if(state==1){
            type="PendingTransPool";
        }
        for(TransPool transPool:pool){
            Transaction transaction=transPool.getTransaction();
            ObjectNode json = JsonUtils.createObjectNode();
            json.put("pool",type);
            json.put("traninfo",Hex.encodeHexString(transaction.toRPCBytes()));
            json.put("tranhash",Hex.encodeHexString(transaction.getHash()));
            json.put("type",transaction.type);
            json.put("nonce",transaction.nonce);
            json.put("fromhash", Hex.encodeHexString(RipemdUtility.ripemd160(SHA3Utility.keccak256(transaction.from))));
            json.put("amount",transaction.amount);
            json.put("fee",transaction.getFee());
            json.put("to",Hex.encodeHexString(transaction.to));
            if(transaction.payload==null){
                json.putNull("payload");
            }else{
                json.put("payload",Hex.encodeHexString(transaction.payload));
            }
            json.put("state",transPool.getState());
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            Date date = new Date(transPool.getDatetime());
            json.put("datatime",sdf.format(date));
            jsonArray.add(json);
        }
        return jsonArray;
    }
}
