package org.nexus.controller;

import org.apache.commons.codec.binary.Hex;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.nexus.ApiResult.APIResult;
import org.nexus.account.PublicKeyHash;
import org.nexus.consensus.pow.EconomicModel;
import org.nexus.consensus.pow.ProposersState;
import org.nexus.core.Block;
import org.nexus.db.AccountState;
import org.nexus.db.StateDB;
import org.nexus.encoding.JSONEncodeDecoder;
import org.nexus.p2p.Peer;
import org.nexus.p2p.PeerServer;
import org.nexus.util.Address;

import java.util.*;
import java.util.stream.Collectors;

import static org.springframework.http.MediaType.APPLICATION_JSON_VALUE;

@RestController
public class NodeInfoController {
    /**
     * P2P 服务端（可选注入）。rest 形态（{@code p2p.mode=rest}）没有 PeerServer bean
     * ——旧代码 required=true 直接导致上下文启动失败（F2 rest 形态验证发现，
     * 2026-10-25）。{@code /peers/status} 在 null 时退化为"无对端"响应。
     */
    @Autowired(required = false)
    private PeerServer peerServer;

    @Value("${nexus.version}")
    private String version;

    @Value("${node-character}")
    private String character;

    @Value("${p2p.mode}")
    private String p2pMode;

    @Value("${p2p.enable-discovery}")
    private boolean enableDiscovery;

    @Value("${p2p.max-blocks-per-transfer}")
    private int maxBlocksPerTransfer;

    @Value("${nexus.consensus.allow-fork}")
    private boolean allowFork;

    @Autowired
    private StateDB stateDB;

    @Autowired
    private JSONEncodeDecoder encodeDecoder;

    @Value("${nexus.consensus.blocks-per-era}")
    int blocksPerEra;

    @Value("${nexus.allow-miner-joins-era}")
    int allowMinersJoinEra;

    @GetMapping(value = {"/version", "/"}, produces = "application/json")
    public Object getVersion() {
        Map<String, Object> info = new HashMap<>();
        info.put("version", this.version);
        info.put("character", character);
        return APIResult.newFailResult(2000, "SUCCESS", info);
    }

    public static Map<String, Object> getPeerInfo(Peer peer) {
        Map<String, Object> res = new HashMap<>();
        res.put(peer.toString(), peer.score);
        return res;
    }

    @GetMapping(value = "/peers/status", produces = "application/json")
    public Object getP2P() {
        Map<String, Object> info = new HashMap<>();
        if (peerServer == null) {
            // rest 形态：无 grpc PeerServer（对端经 miner.validators 配置的 REST 地址）。
            info.put("peers", Collections.emptyList());
            info.put("bootstraps", Collections.emptyList());
            info.put("blockList", Collections.emptyList());
            info.put("trusted", Collections.emptyList());
            info.put("self", null);
        } else {
            info.put("peers", peerServer.getPeers().stream().map(NodeInfoController::getPeerInfo));
            info.put("bootstraps", peerServer.getBootstraps().stream().map(Peer::toString));
            info.put("blockList", peerServer.getPeersCache().getBlocked().stream().map(NodeInfoController::getPeerInfo));
            info.put("trusted", peerServer.getPeersCache().getTrusted().stream().map(Peer::toString));
            info.put("self", peerServer.getSelf().toString());
        }
        info.put("p2pMode", p2pMode);
        info.put("enableDiscovery", enableDiscovery);
        info.put("maxBlocksPerTransfer", maxBlocksPerTransfer);
        info.put("allowFork", allowFork);
        return APIResult.newFailResult(2000, "SUCCESS", info);
    }

    @GetMapping(value = "/blocks/unconfirmed", produces = "application/json")
    public Object getNotConfirmed() {
        return encodeDecoder.encodeBlocks(stateDB.getAll());
    }

    @GetMapping(value = "/proposers", produces = "application/json")
    public Object getProposers() {
        Block best = stateDB.getBestBlock();
        Map<String, Object> res = new HashMap<>();
        res.put("height", best.nHeight);
        if (allowMinersJoinEra >= 0) {
            res.put("enableMinerJoins", true);
            res.put("minerJoinsHeight", allowMinersJoinEra * blocksPerEra + 1);
        } else {
            res.put("enableMinerJoins", false);
        }
        ProposersState proposersState = stateDB.getProposersFactory().getInstance(best);
        res.put("proposers", proposersState.getProposers().stream().map(p -> p.publicKeyHash).toArray());
        res.put("blockList", proposersState.getBlockList().map(this::toProposer));
        res.put("votes", proposersState.getCandidates().stream().map(this::toProposer).toArray());
        return res;
    }

    private Map<String, Object> toProposer(ProposersState.Proposer p){
        Map<String, Object> m = new HashMap<>();
        m.put("publicKeyHash", p.publicKeyHash);
        m.put("amount", p.getAmount());
        m.put("mortgage", p.mortgage);
        m.put("accumulated", p.getAccumulated());
        return m;
    }

    @GetMapping(value = "/account/{account}", produces = APPLICATION_JSON_VALUE)
    public Object getAccount(@PathVariable("account") String account) {
        Block best = stateDB.getBestBlock();
        Optional<PublicKeyHash> publicKeyHash = PublicKeyHash.fromHex(account);
        if (!publicKeyHash.isPresent()) {
            return "invalid account";
        }
        AccountState state = stateDB.getAccount(best.getHash(), publicKeyHash.get().getPublicKeyHash());
        if (state == null) {
            return "database error";
        }
        state.getAccount().setBlockHeight(best.nHeight);
        return encodeDecoder.encode(new Account(
                state.getAccount().getPubkeyHash(),
                state.getAccount().getNonce(),
                state.getAccount().getBalance(),
                state.getAccount().getIncubatecost(),
                state.getAccount().getMortgage(),
                state.getAccount().getVote()
        ));
    }

    public static class Vote{
        public String address;
        public long amount;
        public long accumulated;

        public Vote() {
        }

        public Vote(String address, long amount, long accumulated) {
            this.address = address;
            this.amount = amount;
            this.accumulated = accumulated;
        }
    }

    @GetMapping(value = "/votes/{account}", produces = APPLICATION_JSON_VALUE)
    public Object getVotes(@PathVariable("account") String account) {
        Block best = stateDB.getBestBlock();
        Optional<PublicKeyHash> o = PublicKeyHash.fromHex(account);
        if (!o.isPresent()) {
            return "invalid account";
        }
        PublicKeyHash publicKeyHash = o.get();
        ProposersState state = stateDB.getProposersFactory().getInstance(best);
        return state.getAll().get(publicKeyHash.getHex()).getReceivedVotes()
                .values().stream()
                .map(x -> new Vote(x.from.getAddress(), x.amount, x.accumulated))
                .collect(Collectors.groupingBy(
                        x -> x.address,
                        Collectors.reducing(new Vote(), (x, y) -> {
                            if (x.address == null) return y;
                            if (y.address == null) return x;
                            return new Vote(x.address, x.amount + y.amount, x.accumulated + y.accumulated);
                        })
                )).values();
    }

    @GetMapping(value = "/getAccumulatedByTransactionHash/{transactionHash}", produces = APPLICATION_JSON_VALUE)
    public Object getAccumulatedByAddress(@PathVariable("transactionHash") String transactionHash) throws Exception{
        Block best = stateDB.getBestBlock();
        ProposersState state = stateDB.getProposersFactory().getInstance(best);
        Map<String, Object> res = new HashMap<>();
        res.put("transactionHash", transactionHash);
        res.put("accumulated", state.getAccumulatedByTransactionHash(Hex.decodeHex(transactionHash)).orElse(0L));
        return res;
    }

    private static class Account {
        public byte[] publicKeyHash;

        public String address;

        public long nonce;

        public String balance;

        public String incubateCost;


        public String mortgage;

        public String votes;

        public Account(byte[] publicKeyHash, long nonce, long balance, long incubateCost, long mortgage, long votes) {
            this.publicKeyHash = publicKeyHash;
            this.nonce = nonce;
            this.balance = balance * 1.0 / EconomicModel.NEX + " NEX";
            this.incubateCost = incubateCost * 1.0 / EconomicModel.NEX + " NEX";
            this.mortgage = mortgage * 1.0 / EconomicModel.NEX + " NEX";
            this.votes = votes * 1.0 / EconomicModel.NEX + " NEX";
            this.address = Address.publicKeyHashToAddress(publicKeyHash);
        }
    }
}
