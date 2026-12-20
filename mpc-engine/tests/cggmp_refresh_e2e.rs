//! CGGMP21 份额刷新（key refresh）端到端：n-of-n DKG → 刷新 → 公钥不变 → 刷新后仍可签名。
//!
//! **为什么需要这条链路**：长期密钥不轮换是审计级缺陷；cggmp21 0.6.3 提供的
//! `key_refresh` 只对**非门限**（n-of-n）份额成立（门限份额是 Shamir 分享，
//! 加零和随机量会改变 f(0)，刷新直接毁密钥——上游文档原话 "Doesn't work with
//! general-threshold key shares"）。因此本测试验证 R1 方案的完整闭环：
//!
//! 1. 三方**非门限** keygen（`non_threshold=true`，不调 set_threshold）
//! 2. aux_info + assembleShare → 完整 KeyShare（`vss_setup = None`）
//! 3. 刷新前先签一次名（基线：证明 DKG 产物可用）
//! 4. 三方 key refresh：**聚合公钥逐字节不变**（刷新协议的正确性不变量）
//! 5. 刷新后再签一次名（新 counter）并用**同一公钥**验签——证明刷新产出的
//!    份额可用、旧份额没有残留生效
//!
//! 门限份额拒绝的负向断言在 `cggmp_threshold_e2e.rs`（t=2 份额 refresh 必须报错）。
//!
//! 运行：`cargo test --test cggmp_refresh_e2e`（无需 tls feature 与集群；
//! aux 与 refresh 各含一轮 Paillier 安全素数生成，单套件约 2-4 分钟）。

use mpc_engine::cggmp::CgMessage;
use mpc_engine::cggmp_state::{CgDriverHandle, DriverCommand, DriverReply};

/// 三方驱动句柄 + 消息路由（测试主线扮演协调器——纯字节管道）。
struct Cluster {
    nodes: Vec<CgDriverHandle>,
}

impl Cluster {
    fn new(n: usize) -> Self {
        Self {
            nodes: (0..n).map(|_| CgDriverHandle::start()).collect(),
        }
    }

    /// 路由：broadcast（receiver=None）复制给除 sender 外全部方；p2p 定向。
    fn route(&self, outgoing: &[CgMessage]) -> Vec<Vec<CgMessage>> {
        let n = self.nodes.len();
        let mut inboxes: Vec<Vec<CgMessage>> = vec![vec![]; n];
        for m in outgoing {
            match m.receiver {
                None => {
                    for (j, inbox) in inboxes.iter_mut().enumerate() {
                        if j != usize::from(m.sender) {
                            inbox.push(m.clone());
                        }
                    }
                }
                Some(target) => {
                    let j = usize::from(target);
                    assert!(j < n, "p2p target {j} out of range");
                    inboxes[j].push(m.clone());
                }
            }
        }
        inboxes
    }
}

/// 单方一轮 pump 的状态（outgoing / finished / 聚合公钥）。
type NodeState = (Vec<CgMessage>, bool, Option<String>);

fn expect_pump(reply: DriverReply, ctx: &str) -> NodeState {
    match reply {
        DriverReply::PumpResult {
            outgoing,
            finished,
            aggregate_public_key,
        } => (outgoing, finished, aggregate_public_key),
        other => panic!("{ctx}: expected PumpResult, got {other:?}"),
    }
}

/// 通用协议循环：未完成方的 outgoing → 路由 → 回喂，直至全部 finished。
fn run_until_done(
    cluster: &Cluster,
    mut states: Vec<NodeState>,
    proto: &str,
    make_pump: impl Fn(usize, Vec<CgMessage>) -> DriverCommand,
) -> Vec<NodeState> {
    let mut round = 0usize;
    loop {
        if states.iter().all(|(_, fin, _)| *fin) {
            return states;
        }
        round += 1;
        assert!(round < 200, "{proto}: exceeded 200 rounds — protocol stuck");
        let mut out_all: Vec<CgMessage> = vec![];
        for (out, fin, _) in &states {
            if !fin {
                out_all.extend(out.iter().cloned());
            }
        }
        let inboxes = cluster.route(&out_all);
        let mut next = vec![];
        for (j, st) in states.into_iter().enumerate() {
            if st.1 {
                next.push(st);
                continue;
            }
            let reply = cluster.nodes[j]
                .call(make_pump(j, inboxes[j].clone()))
                .unwrap_or_else(|e| panic!("{proto} round {round} node {j}: {e}"));
            next.push(expect_pump(
                reply,
                &format!("{proto} round {round} node {j}"),
            ));
        }
        states = next;
    }
}

/// n-of-n DKG（non_threshold keygen → aux → assemble），返回三方一致的聚合公钥。
fn run_n_of_n_setup(cluster: &Cluster, sid: &str, n: usize) -> String {
    // Phase 1: 非门限 keygen（t 传 n——引擎要求 non_threshold 时 t==n）
    let keygen_initial: Vec<NodeState> = (0..n)
        .map(|i| {
            let reply = cluster.nodes[i]
                .call(DriverCommand::StartKeygen {
                    session_id: sid.into(),
                    counter: 0,
                    i: i as u16,
                    n: n as u16,
                    t: n as u16,
                    non_threshold: true,
                })
                .unwrap_or_else(|e| panic!("start keygen node {i}: {e}"));
            expect_pump(reply, "keygen initial")
        })
        .collect();
    let keygen_states = run_until_done(cluster, keygen_initial, "keygen", |_j, inc| {
        DriverCommand::PumpKeygen {
            session_id: sid.into(),
            incoming: inc,
        }
    });
    let pks: Vec<String> = keygen_states
        .iter()
        .map(|(_, _, pk)| pk.clone().expect("keygen finished with pk"))
        .collect();
    assert_eq!(pks[0], pks[1], "aggregate pk mismatch: node0 vs node1");
    assert_eq!(pks[0], pks[2], "aggregate pk mismatch: node0 vs node2");
    let pk = pks[0].clone();
    assert_eq!(pk.len(), 66, "compressed SEC1 hex (0x02/03 + 32B)");

    // Phase 2: aux_info
    let aux_initial: Vec<NodeState> = (0..n)
        .map(|i| {
            let reply = cluster.nodes[i]
                .call(DriverCommand::StartAux {
                    session_id: sid.into(),
                    counter: 0,
                    i: i as u16,
                    n: n as u16,
                })
                .unwrap_or_else(|e| panic!("start aux node {i}: {e}"));
            expect_pump(reply, "aux initial")
        })
        .collect();
    let aux_states = run_until_done(cluster, aux_initial, "aux", |_j, inc| {
        DriverCommand::PumpAux {
            session_id: sid.into(),
            incoming: inc,
        }
    });
    assert!(
        aux_states.iter().all(|(_, fin, _)| *fin),
        "aux must finish on all parties"
    );

    // Phase 3: 合成完整 KeyShare
    for (i, node) in cluster.nodes.iter().enumerate() {
        let reply = node
            .call(DriverCommand::AssembleShare {
                session_id: sid.into(),
            })
            .unwrap_or_else(|e| panic!("assemble node {i}: {e}"));
        assert!(
            matches!(reply, DriverReply::ShareAssembled),
            "node {i} assemble failed: {reply:?}"
        );
    }
    pk
}

/// 全体参与方跑一次 key refresh，返回三方一致的（应不变的）聚合公钥。
fn run_refresh(cluster: &Cluster, sid: &str, n: usize, counter: u32) -> String {
    let initial: Vec<NodeState> = (0..n)
        .map(|i| {
            let reply = cluster.nodes[i]
                .call(DriverCommand::StartRefresh {
                    session_id: sid.into(),
                    counter,
                    i: i as u16,
                    n: n as u16,
                })
                .unwrap_or_else(|e| panic!("start refresh node {i}: {e}"));
            expect_pump(reply, "refresh initial")
        })
        .collect();
    let states = run_until_done(cluster, initial, "refresh", |_j, inc| {
        DriverCommand::PumpRefresh {
            session_id: sid.into(),
            incoming: inc,
        }
    });
    let pks: Vec<String> = states
        .iter()
        .map(|(_, _, pk)| pk.clone().expect("refresh finished with pk"))
        .collect();
    assert_eq!(pks[0], pks[1], "refreshed pk mismatch: node0 vs node1");
    assert_eq!(pks[0], pks[2], "refreshed pk mismatch: node0 vs node2");
    pks[0].clone()
}

/// n-of-n 签名（signers 全体参与），返回 (r, s) 大端 hex。
fn run_sign(
    cluster: &Cluster,
    sid: &str,
    counter: u32,
    signers: &[u16],
    msg: [u8; 32],
) -> (String, String) {
    let mut states: Vec<NodeState> = signers
        .iter()
        .map(|&keygen_idx| {
            let i_in_batch = signers.iter().position(|&x| x == keygen_idx).unwrap() as u16;
            let reply = cluster.nodes[usize::from(keygen_idx)]
                .call(DriverCommand::StartSign {
                    session_id: sid.into(),
                    counter,
                    i: i_in_batch,
                    signers_at_keygen: signers.to_vec(),
                    message_hash: msg,
                })
                .unwrap_or_else(|e| panic!("start sign node {keygen_idx}: {e}"));
            expect_pump(reply, "sign initial")
        })
        .collect();
    let mut sig: Option<(String, String)> = None;
    let mut round = 0usize;
    loop {
        if states.iter().all(|(_, fin, _)| *fin) {
            break;
        }
        round += 1;
        assert!(round < 200, "sign: exceeded 200 rounds — protocol stuck");
        let mut out_all: Vec<CgMessage> = vec![];
        for (out, fin, _) in &states {
            if !fin {
                out_all.extend(out.iter().cloned());
            }
        }
        let inboxes = cluster.route(&out_all);
        let mut next = vec![];
        for (batch_pos, st) in states.into_iter().enumerate() {
            if st.1 {
                next.push(st);
                continue;
            }
            let keygen_idx = usize::from(signers[batch_pos]);
            let reply = cluster.nodes[keygen_idx]
                .call(DriverCommand::PumpSign {
                    session_id: sid.into(),
                    incoming: inboxes[keygen_idx].clone(),
                })
                .unwrap_or_else(|e| panic!("sign round {round} node {keygen_idx}: {e}"));
            match reply {
                DriverReply::PumpResult {
                    outgoing, finished, ..
                } => {
                    assert!(!finished, "sign must end with SignatureProduced");
                    next.push((outgoing, finished, None));
                }
                DriverReply::SignatureProduced { r_hex, s_hex } => {
                    if sig.is_none() {
                        sig = Some((r_hex, s_hex));
                    }
                    next.push((vec![], true, None));
                }
                other => panic!("sign round {round}: unexpected {other:?}"),
            }
        }
        states = next;
    }
    sig.expect("signing must produce a signature")
}

fn verify(cluster: &Cluster, sid: &str, r_hex: &str, s_hex: &str, msg: [u8; 32]) -> bool {
    let r_bytes: [u8; 32] = hex::decode(r_hex).unwrap().try_into().unwrap();
    let s_bytes: [u8; 32] = hex::decode(s_hex).unwrap().try_into().unwrap();
    let reply = cluster.nodes[0]
        .call(DriverCommand::VerifySignature {
            session_id: sid.into(),
            signature_r: r_bytes,
            signature_s: s_bytes,
            message_hash: msg,
        })
        .expect("verify call");
    match reply {
        DriverReply::VerificationResult { valid } => valid,
        other => panic!("expected VerificationResult, got {other:?}"),
    }
}

/// 主断言：n-of-n DKG → 刷新前后公钥逐字节不变 → 刷新后的份额仍能签名并验签。
#[test]
fn cggmp_refresh_keeps_public_key_and_yields_usable_shares() {
    let n = 3usize;
    let sid = "e2e-cg-refresh-3";
    let cluster = Cluster::new(n);

    let pk = run_n_of_n_setup(&cluster, sid, n);
    let signers: Vec<u16> = (0..n as u16).collect();

    // ---------- 刷新前先签一次（基线：DKG 产物可用） ----------
    let msg_before = [0x11u8; 32];
    let (r0, s0) = run_sign(&cluster, sid, 0, &signers, msg_before);
    assert!(
        verify(&cluster, sid, &r0, &s0, msg_before),
        "signature before refresh must verify"
    );

    // ---------- 刷新：三方全体参与，公钥必须逐字节不变 ----------
    let refreshed_pk = run_refresh(&cluster, sid, n, 0);
    assert_eq!(
        refreshed_pk, pk,
        "key refresh must keep the aggregate public key unchanged"
    );

    // ---------- 刷新后签名（新 counter / 新消息）并验签 ----------
    let msg_after = [0x22u8; 32];
    let (r1, s1) = run_sign(&cluster, sid, 1, &signers, msg_after);
    assert!(
        verify(&cluster, sid, &r1, &s1, msg_after),
        "refreshed shares must produce a signature valid under the unchanged public key"
    );
    assert_ne!(
        (r0.as_str(), s0.as_str()),
        (r1.as_str(), s1.as_str()),
        "two distinct messages must yield distinct signatures"
    );
}
