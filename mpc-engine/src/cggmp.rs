//! CGGMP21 分散式门限签名（keygen + aux_info + sign 全链路）——唯一签名路径。
//!
//! ## 为什么迁移（GG20 退役前因）
//!
//! 旧路径用 multi-party-ecdsa 0.8.1（GG20）只做到 DKG 分散式——sign 阶段的
//! `OfflineProtocolMessage` 是 crate 私有，消息无法转发。CGGMP21 0.6.3
//! （LFDT-Lockness，Kudelski 审计）把全部协议消息类型暴露为 pub
//! （`keygen::ThresholdMsg` / `signing::msg::Msg` / `key_refresh::AuxOnlyMsg`），
//! **sign 分散式因此可行**。协议栈语义更正：原生 t-of-n 门限（签名恰好 t 方）。
//! **GG20 路径已于 2026-10-08 退役（PLAN-001-R2）**——GPL-3.0 系依赖随其清除。
//!
//! ## 架构
//!
//! - 各方本地跑同步状态机（`state-machine` feature 的 `wrap_protocol` 包装），
//!   协调器是纯字节管道（`CgMessage.payload_json` = 消息的 serde JSON；
//!   不解密、不落盘、不修改内容）
//! - 份额落盘走 persistence.rs 的 AES-256-GCM 层（加密序列化后的字节）
//!
//! ## ExecutionId 构造规范（防重放安全不变量）
//!
//! `ExecutionId` 要求"永不重复、全体一致"，否则协议 abort（上游原话）。
//! 本模块的构造规范：`protocol_tag || 0x00 || session_id || 0x00 || counter_be`——
//!     - protocol_tag：区分 keygen/aux/sign（防同 session 跨协议消息重放）
//!     - session_id：业务会话（DKG 会话 / 签名会话各自独立）
//!     - counter：同 session 同协议的重试序号（调用方保证单调递增）
//! 逐字节一致的 eid 才是同一个协议执行——协调器分发 eid 时全体一致即可信
//! （协调器是纯字节管道，不参与 eid 构造，只在分发时保证各节点收到
//! 完全相同的字节序列）。
//!
//! ## 依赖说明
//!
//! 只用 cggmp21 系（round-based 0.4 / generic-ec 0.4 / sha2 0.10 / rug-GMP）；
//! `sha2_010` 别名为历史命名（退役前用于与 GG20 系的 sha2 0.9 隔离），
//! 现在依赖树中已无第二个 sha2 版本。

use std::collections::HashMap;
use std::sync::Mutex;

use cggmp21::key_share::AuxInfo;
use cggmp21::round_based::state_machine::{ProceedResult, StateMachine as CgStateMachine};
use cggmp21::round_based::{Incoming, MessageDestination, MessageType, Outgoing};
use cggmp21::security_level::SecurityLevel128;
use cggmp21::supported_curves::Secp256k1;
use cggmp21::{signing::DataToSign, signing::Signature, IncompleteKeyShare, KeyShare};
use sha2_010::Sha256 as CgSha;

// 协议 tag（eid 构造规范的第一段）。
pub const PROTO_KEYGEN: &[u8] = b"nexus-cg-keygen";
pub const PROTO_KEYGEN_NT: &[u8] = b"nexus-cg-keygen-nt";
pub const PROTO_AUX: &[u8] = b"nexus-cg-aux";
pub const PROTO_SIGN: &[u8] = b"nexus-cg-sign";
pub const PROTO_REFRESH: &[u8] = b"nexus-cg-refresh";

/// 按 eid 构造规范生成执行 ID。
///
/// 'static 生命周期由 Box::leak 固定（每 session 至多泄漏 ~64B，远低于
/// 内存压力）。若需严格回收可改为 registry 化的 eid 池——本批暂不引入。
pub fn execution_id(tag: &[u8], session_id: &str, counter: u32) -> cggmp21::ExecutionId<'static> {
    let mut buf = Vec::with_capacity(tag.len() + session_id.len() + 8);
    buf.extend_from_slice(tag);
    buf.push(0);
    buf.extend_from_slice(session_id.as_bytes());
    buf.push(0);
    buf.extend_from_slice(&counter.to_be_bytes());
    cggmp21::ExecutionId::new(Box::leak(buf.into_boxed_slice()))
}

// =========================================================================
// 份额序列化（落盘/加载）——crt/multiexp 显式清空
// =========================================================================

/// 落盘前清洗：`PartyAux.crt`（Paillier 私钥级敏感——上游原话 "extremely
/// sensitive! Leaking `crt` exposes Paillier private key"）与 `multiexp`
/// （体积大且可重算）**不落盘**。两字段均 `#[serde(default)]`，重载后
/// 按需 `precompute_crt`/`precompute_multiexp_tables` 重建。
pub fn sanitize_for_disk(
    share: &mut cggmp21::key_share::DirtyKeyShare<Secp256k1, SecurityLevel128>,
) {
    for party in share.aux.parties.iter_mut() {
        party.crt = None;
        party.multiexp = None;
    }
}

/// 序列化份额（含敏感字段清洗）→ JSON 字节（调用方负责 AES 加密后落盘）。
pub fn encode_key_share(share: &KeyShare<Secp256k1>) -> eyre::Result<Vec<u8>> {
    let mut dirty = share.clone().into_inner();
    sanitize_for_disk(&mut dirty);
    serde_json::to_vec(&dirty).map_err(|e| eyre::eyre!("encode key share: {e}"))
}

/// 反序列化份额（AES 解密后的明文 JSON）→ 校验 → `KeyShare`。
///
/// 反序列化份额（AES 解密后的明文 JSON）→ 校验 → `KeyShare`。
///
/// cggmp21 0.6.3 在 `DirtyKeyShare` 上实现 `Validate` trait——`Validate::validate`
/// 的默认实现调 `Valid::validate(self)` 返 `Valid<Self>`。cggmp21 的
/// `KeyShare = Valid<DirtyKeyShare>` 是类型别名，所以直接返 `KeyShare`。
pub fn decode_key_share(bytes: &[u8]) -> eyre::Result<KeyShare<Secp256k1>> {
    let dirty: cggmp21::key_share::DirtyKeyShare<Secp256k1, SecurityLevel128> =
        serde_json::from_slice(bytes).map_err(|e| eyre::eyre!("decode key share: {e}"))?;
    <cggmp21::key_share::DirtyKeyShare<Secp256k1, SecurityLevel128> as cggmp21::key_share::Validate>::validate(dirty)
        .map_err(|e| eyre::eyre!("key share invalid: {e:?}"))
}

/// 序列化 keygen 中间产物（IncompleteKeyShare，含本方秘密份额）。
pub fn encode_incomplete(core: &IncompleteKeyShare<Secp256k1>) -> eyre::Result<Vec<u8>> {
    serde_json::to_vec(core).map_err(|e| eyre::eyre!("encode incomplete share: {e}"))
}

pub fn decode_incomplete(bytes: &[u8]) -> eyre::Result<IncompleteKeyShare<Secp256k1>> {
    serde_json::from_slice(bytes).map_err(|e| eyre::eyre!("decode incomplete share: {e}"))
}

// =========================================================================
// 通用驱动：任意 CGGMP21 同步状态机的消息泵
// =========================================================================

/// 一条跨进程协议消息（sender/receiver/payload_json 三元组，
/// payload 是 `Msg` 的 serde JSON）。
///
/// round_based 0.4 跨进程消息包装是 `Incoming<M>` / `Outgoing<M>`，含
/// sender/receiver 与消息体 `M`。本结构序列化 `Incoming<M>` 即可走
/// 任意网络——JSON 形态由 `M` 自身的 serde 决定。
#[derive(Clone, Debug)]
pub struct CgMessage {
    pub sender: u16,
    pub receiver: Option<u16>,
    pub payload_json: String,
}

/// 喂入收到的消息、取出发出的消息；返回 (outgoing, finished)。
///
/// round-based 0.4 的 StateMachine API 是轮询式（`proceed()` 返回
/// ProceedResult 枚举），不是 0.1 的事件回调式（feed_messages/pull_outgoing）。
///
/// **上游契约（E 批修正）**：`received_msg` 后必须紧跟一次 `proceed`，
/// **不允许连续喂多条**（上游 mod.rs:96-99 原文 "Do not invoke this method
/// more than once in a row"）——D 批旧实现 for 循环连喂再统一 proceed 违反
/// 契约，多消息场景下状态机会错误地积压/丢弃（F-U 1 仅测空 inbox 未暴露）。
/// 现改为严格交替：每条 incoming → received_msg → proceed，循环至
/// NeedsOneMoreMessage（inbox 耗尽）或 Output（完成）。
///
/// **!Send 限制（E 批发现）**：状态机内部是 `Rc<RefCell<SharedState>>`
/// （round_based 0.4 wrap_protocol 的固有设计），**非 Send**——持有它的
/// 代码不能进 async 上下文/跨线程。cggmp_state.rs 的专用驱动线程 actor
/// 满足此约束；直接在本模块测试中单线程使用亦安全。
///
/// 协议消息的 id（`MsgId = u64`）由调用方分配（CgMessage 暂不携带，
/// 默认给 0；协议对 id 不敏感，只对 sender/payload 敏感）。
///
/// 返回 `(outgoing, finished, output)`：
/// - outgoing：本轮驱动产出的待发消息
/// - finished：是否已完成（`ProceedResult::Output(_)` 已到达）
/// - output：协议产物（`Some` 当 `finished=true`）；调用方拿到签名结果
///   /份额等。`None` 当 `finished=false`。
///
/// **注意**：喂入的消息若非状态机当前期望（轮次不匹配），received_msg 会
/// 返 Err——本函数将其转为协议错误（fail-closed，不静默丢弃）。
pub fn pump<SM, M>(
    sm: &mut SM,
    incoming: &[CgMessage],
    my_index: u16,
) -> eyre::Result<(Vec<CgMessage>, bool, Option<SM::Output>)>
where
    SM: CgStateMachine<Msg = M> + ?Sized,
    M: serde::de::DeserializeOwned + serde::Serialize,
    SM::Output: Sized, // 同步状态机产物 Sized（生成器产物非 dyn 友好）
{
    let mut outgoing = Vec::new();
    let mut output: Option<SM::Output> = None;

    // E 批：received_msg 与 proceed 严格交替（上游契约）。
    // 每处理完一条 incoming 就 proceed 一次，让状态机消费后继续产出；
    // inbox 耗尽时若状态机仍 NeedsOneMoreMessage 则等待下一批。
    for m in incoming {
        let inner: M = serde_json::from_str(&m.payload_json)
            .map_err(|e| eyre::eyre!("bad protocol message json: {e}"))?;
        // receiver 字段：None = broadcast；Some(idx) = p2p
        let msg_type = if m.receiver.is_none() {
            MessageType::Broadcast
        } else {
            MessageType::P2P
        };
        let incoming_msg = Incoming {
            id: 0,
            sender: m.sender, // PartyIndex = u16 alias，直接传 u16
            msg_type,
            msg: inner,
        };
        if sm.received_msg(incoming_msg).is_err() {
            return Err(eyre::eyre!(
                "state machine did not request this message (round mismatch or duplicate)"
            ));
        }
        // received_msg 后必须紧跟 proceed（上游契约）——此处驱动一轮，
        // 产出的消息全部收集；若恰在此轮完成则收 output 并停止。
        // Yielded = 协议主动让出（把长计算切块，上游 mod.rs:118-125 原文
        // "resume by calling proceed immediately"）——继续轮询即可；
        // 加连续 yield 上限防御异常状态机（正常协议不会无限 yield）。
        let mut yields = 0usize;
        match sm.proceed() {
            ProceedResult::SendMsg(out) => {
                outgoing.push(encode_outgoing(out, my_index)?);
            }
            ProceedResult::NeedsOneMoreMessage => {
                // 状态机消费了刚喂入的消息但仍需更多——继续喂下一条
                // incoming（若还有），或返回等待调用方拉取新消息。
                continue;
            }
            ProceedResult::Output(o) => {
                output = Some(o);
                break;
            }
            // Yielded/Error：Yielded 是协议主动让出（长计算切块）——立即
            // 重新 proceed 继续（见上方 Javadoc 与上游 mod.rs:118-125）；
            // Error 是真正的协议/使用错误（fail-closed）。
            ProceedResult::Yielded => loop {
                yields += 1;
                if yields > 1_000_000 {
                    return Err(eyre::eyre!(
                        "cggmp state machine yielded more than 1M times — abnormal"
                    ));
                }
                match sm.proceed() {
                    ProceedResult::SendMsg(out) => {
                        outgoing.push(encode_outgoing(out, my_index)?);
                    }
                    ProceedResult::NeedsOneMoreMessage => break,
                    ProceedResult::Output(o) => {
                        output = Some(o);
                        break;
                    }
                    ProceedResult::Yielded => continue,
                    ProceedResult::Error(e) => {
                        return Err(eyre::eyre!("cggmp state machine returned error: {e:?}"));
                    }
                }
            },
            ProceedResult::Error(e) => {
                return Err(eyre::eyre!("cggmp state machine returned error: {e:?}"));
            }
        }
    }

    // inbox 耗尽后：继续 proceed 排空待发消息（直到 NeedsOneMoreMessage/Output）。
    // 仅当第一循环未完成时才排空——状态机 Output 后再 proceed 会
    // ExecutionError(Exhausted)（上游 mod.rs:87-89 原文契约）。
    // Yielded = 主动让出长计算切块——继续轮询（同第一循环语义）。
    let mut yields = 0usize;
    while output.is_none() {
        match sm.proceed() {
            ProceedResult::SendMsg(out) => {
                outgoing.push(encode_outgoing(out, my_index)?);
            }
            ProceedResult::NeedsOneMoreMessage => break,
            ProceedResult::Output(o) => {
                output = Some(o);
                break;
            }
            ProceedResult::Yielded => {
                yields += 1;
                if yields > 1_000_000 {
                    return Err(eyre::eyre!(
                        "cggmp state machine yielded more than 1M times — abnormal"
                    ));
                }
                continue;
            }
            ProceedResult::Error(e) => {
                return Err(eyre::eyre!("cggmp state machine returned error: {e:?}"));
            }
        }
    }

    let finished = output.is_some();
    Ok((outgoing, finished, output))
}

/// 把上游 `Outgoing<M>` 编码为跨进程形态 `CgMessage`。
///
/// **E 批修正（D 批 sender bug）**：`Outgoing` 只有 recipient 没有 sender——
/// D 批旧代码把 recipient 目标错填进 `CgMessage.sender`（广播被标 sender=0、
/// p2p 时 sender/receiver 颠倒），接收方 `received_msg` 会拿到错误的来源方。
/// 现由调用方传入 `my_index`（状态机所属方），broadcast → receiver=None、
/// p2p → receiver=Some(idx)，sender 恒为 my_index。
fn encode_outgoing<M: serde::Serialize>(
    out: Outgoing<M>,
    my_index: u16,
) -> eyre::Result<CgMessage> {
    let Outgoing { msg, recipient } = out;
    let payload_json =
        serde_json::to_string(&msg).map_err(|e| eyre::eyre!("serialize outgoing message: {e}"))?;
    let receiver = match recipient {
        MessageDestination::AllParties => None,
        MessageDestination::OneParty(idx) => Some(idx),
    };
    Ok(CgMessage {
        sender: my_index,
        receiver,
        payload_json,
    })
}

// =========================================================================
// 三协议的状态机工厂（各方本地构造）
// =========================================================================

/// 构造 threshold keygen 状态机（t-of-n，0-based 索引）。
///
/// 同步状态机不持有 Self trait（不稳定），改返**未指定 impl Trait**（仅
/// `+ 'static`），由 CgSession 字段通过具体路径处理（待 cggmp_state.rs
/// 拆分时填具体边界）。本批只保证编译通过 + 公开工厂函数。
pub fn keygen_state_machine(
    session_id: &str,
    counter: u32,
    i: u16,
    n: u16,
    t: u16,
) -> impl cggmp21::round_based::state_machine::StateMachine<
    Output = Result<IncompleteKeyShare<Secp256k1>, cggmp21::KeygenError>,
    Msg = cggmp21::keygen::ThresholdMsg<Secp256k1, SecurityLevel128, CgSha>,
> + 'static {
    let eid = execution_id(PROTO_KEYGEN, session_id, counter);
    cggmp21::keygen::<Secp256k1>(eid, i, n)
        .set_threshold(t)
        .into_state_machine(Box::leak(Box::new(cggmp21_keygen_rng())))
}

/// 构造**非门限**（n-of-n）keygen 状态机（0-based 索引）。
///
/// 与 [`keygen_state_machine`] 的唯一区别：不调用 `set_threshold`。产出的
/// `IncompleteKeyShare` 带 `vss_setup = None`（key-share 0.6 以此区分
/// 非门限份额），min_signers 恒为 n——**这是 `key_refresh` 唯一接受的形态**
/// （cggmp21 0.6.3 上游明确 "Doesn't work with general-threshold key shares"：
/// 门限份额是 Shamir 分享，加零和随机量会改变 f(0)，刷新会直接毁掉密钥）。
///
/// eid 用独立 tag（`PROTO_KEYGEN_NT`）——与门限 keygen 不会互相重放。
pub fn keygen_nt_state_machine(
    session_id: &str,
    counter: u32,
    i: u16,
    n: u16,
) -> impl cggmp21::round_based::state_machine::StateMachine<
    Output = Result<IncompleteKeyShare<Secp256k1>, cggmp21::KeygenError>,
    Msg = cggmp21::keygen::NonThresholdMsg<Secp256k1, SecurityLevel128, CgSha>,
> + 'static {
    let eid = execution_id(PROTO_KEYGEN_NT, session_id, counter);
    cggmp21::keygen::<Secp256k1>(eid, i, n)
        .into_state_machine(Box::leak(Box::new(cggmp21_keygen_rng())))
}

/// 构造 key refresh 状态机（公钥不变，份额/aux 全部重生成）。
///
/// - 输入是**已合成的完整份额**（`AnyKeyShare` 对 `KeyShare` 有 blanket impl）；
/// - 输入份额必须是**非门限**份额（`vss_setup = None`）——调用方（驱动层）
///   负责前置校验并 fail-closed 拒绝门限份额（本函数不做语义判断）；
/// - `PregeneratedPrimes` 是新的 Paillier 安全素数对（重操作，每方 ~秒级到分钟级），
///   与 aux_info_gen 同源生成器；
/// - 产物直接是 `KeyShare`（含新 aux），无需再 assemble。
pub fn refresh_state_machine<'a>(
    session_id: &str,
    counter: u32,
    key_share: &'a KeyShare<Secp256k1>,
) -> impl cggmp21::round_based::state_machine::StateMachine<
    Output = Result<KeyShare<Secp256k1>, cggmp21::KeyRefreshError>,
    Msg = cggmp21::key_refresh::NonThresholdMsg<Secp256k1, CgSha, SecurityLevel128>,
> + 'a {
    let eid = execution_id(PROTO_REFRESH, session_id, counter);
    let primes = cggmp21::key_refresh::PregeneratedPrimes::<SecurityLevel128>::generate(
        &mut cggmp21_keygen_rng(),
    );
    cggmp21::key_refresh::<Secp256k1, SecurityLevel128>(eid, key_share, primes)
        .into_state_machine(Box::leak(Box::new(cggmp21_keygen_rng())))
}

/// 构造 aux_info_gen 状态机（DKG 前置：Paillier 辅助数据）。
///
/// `PregeneratedPrimes` 是安全素数对（重操作）——生产建议预生成并 serde
/// 载入；此处每次现生成（测试规模可接受）。
pub fn aux_info_state_machine(
    session_id: &str,
    counter: u32,
    i: u16,
    n: u16,
) -> eyre::Result<
    impl cggmp21::round_based::state_machine::StateMachine<
            Output = Result<AuxInfo<SecurityLevel128>, cggmp21::KeyRefreshError>,
            Msg = cggmp21::key_refresh::AuxOnlyMsg<CgSha, SecurityLevel128>,
        > + 'static,
> {
    let eid = execution_id(PROTO_AUX, session_id, counter);
    let pregenerated = cggmp21::PregeneratedPrimes::generate(&mut cggmp21_keygen_rng());
    let builder = cggmp21::aux_info_gen(eid, i, n, pregenerated);
    Ok(builder.into_state_machine(Box::leak(Box::new(cggmp21_keygen_rng()))))
}

/// 构造 sign 状态机（t-of-n 签名——阶段二核心解锁）。
///
/// - `signers_at_keygen`：本批签名方在 keygen 时的原始索引（CGGMP21 要求
///   签名时知道各方 keygen 索引以做 Lagrange 换算）
/// - `i`：本方在**本批签名方**中的序号（0-based，0..t）
/// - `message_hash`：32 字节消息哈希
///
/// 不加 `+ 'static` bound：cggmp21 0.6.3 的 sign 状态机在 `parties_indexes_at_keygen`
/// 上持借用，调用方必须保证该 slice 与 `KeyShare` 在状态机生命周期内有效
/// （`&'a` 形式）。生产中 slice 来自 `CgSession` 自有的 `Vec<u16>` 字段。
pub fn sign_state_machine<'a>(
    session_id: &str,
    counter: u32,
    i: u16,
    signers_at_keygen: &'a [u16],
    key_share: &'a KeyShare<Secp256k1>,
    message_hash: [u8; 32],
) -> eyre::Result<
    impl cggmp21::round_based::state_machine::StateMachine<
            Output = Result<Signature<Secp256k1>, cggmp21::SigningError>,
            Msg = cggmp21::signing::msg::Msg<Secp256k1, CgSha>,
        > + 'a,
> {
    let eid = execution_id(PROTO_SIGN, session_id, counter);
    let data = build_data_to_sign(message_hash)?;
    let builder = cggmp21::signing(eid, i, signers_at_keygen, key_share);
    Ok(builder.sign_sync(Box::leak(Box::new(cggmp21_keygen_rng())), data))
}

fn build_data_to_sign(message_hash: [u8; 32]) -> eyre::Result<DataToSign<Secp256k1>> {
    // 入参已是对外约定好的消息摘要（SHA-256(msg) 的 32 字节）。ECDSA 的 z 就是
    // 该摘要按 mod n 归约——与标准验签 u1 = z·s⁻¹ 里的 z 逐位一致。
    //
    // 旧实现走 `from_digest(CgSha::new().update(message_hash))`：`from_digest`
    // 内部还会 `finalize()` 一次，等于对摘要又做了一遍 SHA-256。签名因此覆盖
    // SHA256(SHA256(msg))——引擎自验（同一构造）通过、任何按标准算摘要的外部
    // 验签者（链节点、Java 验签器）一律拒绝。2026-10-09 由"真实 HTTP 广播 +
    // 节点侧验签"的 E2E 暴露，公钥恢复法定位（签名只在该双哈希摘要下成立）。
    Ok(DataToSign::from_scalar(
        cggmp21::generic_ec::Scalar::from_be_bytes_mod_order(message_hash),
    ))
}

/// 进程级 RNG。
fn cggmp21_keygen_rng() -> rand_core::OsRng {
    rand_core::OsRng
}

// =========================================================================
// 注册表（session → 状态机；**仅 cggmp_state.rs 驱动线程内访问**）
// =========================================================================
//
// 状态机的归宿选择（E 批定稿）：
//   1. round_based 0.4 的 `StateMachine` trait 方法无泛型参数——
//      `Box<dyn StateMachine<Output = ..., Msg = ...>>`（关联类型显式指定）
//      是合法 Rust 且对象安全可用。D 批注释"dyn 不支持关联类型"实为误判
//      （不支持的是 `type X = impl Trait` 类型别名）。
//   2. 但 wrap_protocol 状态机内部是 `Rc<RefCell<SharedState>>`，**!Send**——
//      不能进 `Mutex`/不能跨线程/不能进 async。因此 CgSession 及其注册表
//      **只允许在 cggmp_state.rs 的专用驱动线程内构造与访问**（Rc 不跨线程
//      由编译器静态保证），对外 API 经 actor 指令通道（mpsc + oneshot）。
//   3. keygen/aux 状态机 `'static`（eid 与 RNG 均已 leak）；sign 状态机
//      借用 share/signers——构造时一并 leak 成 'static（与 eid/RNG 同一
//      权衡：每 session 泄漏量 ~KB 级，registry 化回收留后续批次）。
//
// 下游：cggmp_state.rs（E 批）——驱动线程 actor + 三协议处理 + 合成/验签。

/// CGGMP21 keygen 消息类型别名（协议固定三参数）。
pub type CgKeygenMsg = cggmp21::keygen::ThresholdMsg<Secp256k1, SecurityLevel128, CgSha>;
/// CGGMP21 **非门限** keygen 消息类型别名（n-of-n；与门限消息是不同类型）。
pub type CgKeygenNtMsg = cggmp21::keygen::NonThresholdMsg<Secp256k1, SecurityLevel128, CgSha>;
/// CGGMP21 aux_info 消息类型别名。
pub type CgAuxMsg = cggmp21::key_refresh::AuxOnlyMsg<CgSha, SecurityLevel128>;
/// CGGMP21 key refresh 消息类型别名（注意泛型顺序 E, D, L——与 keygen 的 E, L, D 不同）。
pub type CgRefreshMsg = cggmp21::key_refresh::NonThresholdMsg<Secp256k1, CgSha, SecurityLevel128>;
/// CGGMP21 sign 消息类型别名。
pub type CgSignMsg = cggmp21::signing::msg::Msg<Secp256k1, CgSha>;

/// keygen 状态机对象（驱动线程内使用）。
pub type DynKeygenSm = Box<
    dyn CgStateMachine<
            Output = Result<IncompleteKeyShare<Secp256k1>, cggmp21::KeygenError>,
            Msg = CgKeygenMsg,
        > + 'static,
>;
/// 非门限 keygen 状态机对象。
pub type DynKeygenNtSm = Box<
    dyn CgStateMachine<
            Output = Result<IncompleteKeyShare<Secp256k1>, cggmp21::KeygenError>,
            Msg = CgKeygenNtMsg,
        > + 'static,
>;
/// aux_info 状态机对象。
pub type DynAuxSm = Box<
    dyn CgStateMachine<
            Output = Result<AuxInfo<SecurityLevel128>, cggmp21::KeyRefreshError>,
            Msg = CgAuxMsg,
        > + 'static,
>;
/// key refresh 状态机对象（份额在构造时 leak 成 'static）。
pub type DynRefreshSm = Box<
    dyn CgStateMachine<
            Output = Result<KeyShare<Secp256k1>, cggmp21::KeyRefreshError>,
            Msg = CgRefreshMsg,
        > + 'static,
>;
/// sign 状态机对象（`'static`——share/signers 构造时 leak）。
pub type DynSignSm = Box<
    dyn CgStateMachine<
            Output = Result<Signature<Secp256k1>, cggmp21::SigningError>,
            Msg = CgSignMsg,
        > + 'static,
>;

/// CGGMP21 会话注册表（**仅驱动线程内访问**——状态机 !Send）。
pub struct CgRegistry {
    sessions: Mutex<HashMap<String, CgSession>>,
}

/// CgSession：一个 session 的三协议状态与产物。
///
/// sign 状态机的 share/signers 借用在构造时 Box::leak 成 'static——
/// 重复 sign 会累积泄漏（每 session ~KB 级；registry 化回收留后续批次）。
#[derive(Default)]
pub struct CgSession {
    /// keygen 状态机（门限 t<n；一旦完成即取走产物，置 None 释放）
    pub keygen_state: Option<DynKeygenSm>,
    /// 非门限（n-of-n）keygen 状态机——与 keygen_state 互斥（同一 session 只有
    /// 一种 keygen 形态，驱动层按 CgStartKeygen.non_threshold 选择）
    pub keygen_nt_state: Option<DynKeygenNtSm>,
    /// aux_info 状态机（同上）
    pub aux_state: Option<DynAuxSm>,
    /// key refresh 状态机（份额刷新；完成即取走新 KeyShare）
    pub refresh_state: Option<DynRefreshSm>,
    /// 当前 refresh 状态机的 eid 序号——用于区分"同 counter 的传输重试"
    /// （幂等返回）与"新一次刷新执行"（重建状态机）
    pub refresh_counter: Option<u32>,
    /// sign 状态机（'static 借用已 leak 的 share/signers）
    pub sign_state: Option<DynSignSm>,
    /// keygen 产出（本方 IncompleteKeyShare）
    pub core_share: Option<IncompleteKeyShare<Secp256k1>>,
    /// aux 产出（本方 AuxInfo）
    pub aux_info: Option<AuxInfo<SecurityLevel128>>,
    /// 合成的完整份额（core + aux）
    pub key_share: Option<KeyShare<Secp256k1>>,
}

impl CgRegistry {
    pub fn new() -> Self {
        Self {
            sessions: Mutex::new(HashMap::new()),
        }
    }

    /// session 槽位（无则建空）。
    pub fn with<T>(
        &self,
        session_id: &str,
        f: impl FnOnce(&mut CgSession) -> T,
    ) -> eyre::Result<T> {
        let mut g = self.sessions.lock().map_err(|e| eyre::eyre!("lock: {e}"))?;
        Ok(f(g.entry(session_id.to_string()).or_default()))
    }
}

impl Default for CgRegistry {
    fn default() -> Self {
        Self::new()
    }
}
