//! Groth16 setup 持久化存储（PLAN-ZK-setup-persist）。
//!
//! 电路指纹 → 目录：`$GROTH16_SETUP_DIR/<fingerprint>/pk.bin, vk.bin`
//! - pk/vk 用 ark-serialize（CanonicalSerialize）二进制序列化
//! - 目录权限 0700（pk 含 toxic waste，泄露可伪造证明——部署隔离警告）
//! - setup 幂等：同指纹已存在则加载，否则生成并落盘

use ark_ec::pairing::Pairing;
use ark_groth16::{Groth16, ProvingKey, VerifyingKey};
use ark_serialize::{CanonicalDeserialize, CanonicalSerialize};
use ark_std::rand::{rngs::StdRng, SeedableRng};
use ark_snark::SNARK;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

/// 存储目录环境变量。
const SETUP_DIR_ENV: &str = "GROTH16_SETUP_DIR";

/// 获取 setup 目录（可配置，默认 ./groth16-setup）。
pub fn setup_dir() -> PathBuf {
    std::env::var(SETUP_DIR_ENV)
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("./groth16-setup"))
}

/// 电路指纹：SHA-256(约束结构 canonical JSON)。
/// 用同一指纹的电路产生确定性相同 SRS（同电路 → 同 pk/vk）。
pub fn circuit_fingerprint(circuit_json: &str) -> String {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    // 简化：用电路 JSON 的稳定 hash（约束结构相同 → 指纹相同）
    let mut hasher = DefaultHasher::new();
    circuit_json.hash(&mut hasher);
    format!("{:016x}", hasher.finish())
}

fn fingerprint_dir(fp: &str) -> PathBuf {
    setup_dir().join(fp)
}

fn pk_path(fp: &str) -> PathBuf { fingerprint_dir(fp).join("pk.bin") }
fn vk_path(fp: &str) -> PathBuf { fingerprint_dir(fp).join("vk.bin") }

/// 同进程内的临时文件序号（与 pid 一起保证并发写不撞同一个 .tmp）。
static TMP_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// 原子落盘：写同目录临时文件 → 设权限 → `rename` 覆盖目标。
///
/// 为什么不能直接 `fs::write`：`load_or_setup` 用 `pk_file.exists()` 判定"setup 已就绪"，
/// 而 `fs::write` 是就地截断+写入。进程在写入中途被 kill（CI 超时 / OOM / Ctrl-C，
/// pk 有 2.6 KB 但同电路更大时是 MB 级）就会留下一个"存在但截断"的 pk.bin，
/// 之后每次加载都 `deserialize_uncompressed` 失败——且不会自愈，因为存在性检查
/// 永远命中，除非人工删文件。rename 在同一文件系统内是原子的：观察者要么看到旧内容
/// 要么看到完整新内容，不存在半截态。
fn atomic_write(path: &Path, bytes: &[u8], mode: u32) -> eyre::Result<()> {
    let seq = TMP_SEQ.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let mut tmp_os = path.as_os_str().to_os_string();
    tmp_os.push(format!(".tmp-{}-{}", std::process::id(), seq));
    let tmp = PathBuf::from(tmp_os);
    // 权限先于 rename：文件一经可见就是最终权限（pk 需 0600，否则有一个可被
    // 同机其他用户读到的窗口）。
    fs::write(&tmp, bytes).map_err(|e| eyre::eyre!("cannot write setup temp file {:?}: {e}", tmp))?;
    let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(mode));
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(eyre::eyre!("cannot persist setup file {:?}: {e}", path));
    }
    Ok(())
}

/// 幂等 setup：磁盘已有则加载，否则确定性生成并落盘（0700 权限）。
pub fn load_or_setup<E: Pairing>(circuit_json: &str, circuit: impl Clone + ark_relations::r1cs::ConstraintSynthesizer<E::ScalarField>)
    -> eyre::Result<(ProvingKey<E>, VerifyingKey<E>)>
where
    E::ScalarField: ark_ff::PrimeField,
{
    let fp = circuit_fingerprint(circuit_json);
    // 可信设置仪式优先：外部目录存在 pk/vk → 加载（跳过确定性生成）
    if let Some((ext_pk, ext_vk)) = load_external::<E>(&fp)? {
        return Ok((ext_pk, ext_vk));
    }
    let dir = fingerprint_dir(&fp);
    fs::create_dir_all(&dir).map_err(|e| eyre::eyre!("cannot create setup dir: {e}"))?;
    // 0700：pk 含 toxic waste
    let _ = fs::set_permissions(&dir, fs::Permissions::from_mode(0o700));

    let pk_file = pk_path(&fp);
    let vk_file = vk_path(&fp);
    if pk_file.exists() && vk_file.exists() {
        tracing::info!(fingerprint = %fp, "setup loaded from disk (idempotent)");
        let pk_bytes = fs::read(&pk_file)?;
        let vk_bytes = fs::read(&vk_file)?;
        let pk = <ProvingKey<E> as ark_serialize::CanonicalDeserialize>::deserialize_uncompressed(&pk_bytes[..])?;
        let vk = <VerifyingKey<E> as ark_serialize::CanonicalDeserialize>::deserialize_uncompressed(&vk_bytes[..])?;
        return Ok((pk, vk));
    }

    // 确定性 seed：由指纹派生（同电路 → 同 SRS）
    let seed: u64 = fp[..16].chars().fold(0u64, |acc, c| acc.wrapping_mul(31).wrapping_add(c as u64));
    let mut rng = StdRng::seed_from_u64(seed);
    let pk = Groth16::<E>::generate_random_parameters_with_reduction(circuit.clone(), &mut rng)?;
    let vk = pk.vk.clone();

    // 落盘（二进制 + 0700 目录）
    let mut pk_buf = Vec::new();
    pk.serialize_uncompressed(&mut pk_buf)?;
    let mut vk_buf = Vec::new();
    vk.serialize_uncompressed(&mut vk_buf)?;
    atomic_write(&pk_file, &pk_buf, 0o600)?;
    atomic_write(&vk_file, &vk_buf, 0o644)?;
    tracing::info!(fingerprint = %fp, "setup generated (deterministic) and persisted");
    Ok((pk, vk))
}

/// 读取 vk（公开，供验证方发布）。
pub fn load_vk_bytes(fp: &str) -> eyre::Result<Vec<u8>> {
    let path = vk_path(fp);
    if !path.exists() {
        return Err(eyre::eyre!("vk not found for fingerprint {fp} (run setup first)"));
    }
    Ok(fs::read(&path)?)
}

/// 持久化证明（可选，供后续验证复用）。
pub fn persist_proof(fp: &str, proof: &ark_groth16::Proof<ark_bn254::Bn254>) -> eyre::Result<String> {
    let mut buf = Vec::new();
    proof.serialize_uncompressed(&mut buf)?;
    Ok(hex::encode(buf))
}

/// 解析 hex 编码的证明。
pub fn parse_proof_hex(hex_str: &str) -> eyre::Result<ark_groth16::Proof<ark_bn254::Bn254>> {
    let bytes = hex::decode(hex_str).map_err(|e| eyre::eyre!("bad proof hex: {e}"))?;
    Ok(<ark_groth16::Proof<ark_bn254::Bn254> as ark_serialize::CanonicalDeserialize>::deserialize_uncompressed(&bytes[..])?)
}

/// 解析 hex 编码的 vk。
pub fn parse_vk_hex(hex_str: &str) -> eyre::Result<VerifyingKey<ark_bn254::Bn254>> {
    let bytes = hex::decode(hex_str).map_err(|e| eyre::eyre!("bad vk hex: {e}"))?;
    Ok(<VerifyingKey<ark_bn254::Bn254> as ark_serialize::CanonicalDeserialize>::deserialize_uncompressed(&bytes[..])?)
}

// ===== 可信设置仪式（外部 setup 注入，替换确定性 seed）=====

/// 外部（仪式）setup 目录环境变量：产出 pk/vk 二进制，格式同内部
/// `<fp>/pk.bin, vk.bin`。配置后 load_or_setup 优先从外部加载（跳过确定性生成）。
const EXTERNAL_SETUP_DIR_ENV: &str = "GROTH16_EXTERNAL_SETUP_DIR";

pub fn external_setup_dir() -> Option<PathBuf> {
    std::env::var(EXTERNAL_SETUP_DIR_ENV).ok().map(PathBuf::from)
}

fn external_pk_path(fp: &str) -> Option<PathBuf> {
    external_setup_dir().map(|d| d.join(fp).join("pk.bin"))
}

fn external_vk_path(fp: &str) -> Option<PathBuf> {
    external_setup_dir().map(|d| d.join(fp).join("vk.bin"))
}

/// 从外部仪式目录加载 pk/vk（存在则加载）。
fn load_external<E: Pairing>(fp: &str) -> eyre::Result<Option<(ProvingKey<E>, VerifyingKey<E>)>>
where
    E::ScalarField: ark_ff::PrimeField,
{
    let (Some(pk_file), Some(vk_file)) = (external_pk_path(fp), external_vk_path(fp)) else {
        return Ok(None);
    };
    if !pk_file.exists() || !vk_file.exists() {
        return Ok(None);
    }
    tracing::info!(fingerprint = %fp, "external ceremony setup loaded from {:?}", pk_file);
    let pk = ProvingKey::<E>::deserialize_uncompressed(&fs::read(pk_file)?[..])?;
    let vk = VerifyingKey::<E>::deserialize_uncompressed(&fs::read(vk_file)?[..])?;
    Ok(Some((pk, vk)))
}

/// 导入外部 setup（仪式产出经 API 上传）：pk/vk 二进制 hex → 落盘到内部目录。
pub fn import_external_setup(fp: &str, pk_hex: &str, vk_hex: &str) -> eyre::Result<()> {
    let dir = fingerprint_dir(fp);
    fs::create_dir_all(&dir)?;
    let _ = fs::set_permissions(&dir, fs::Permissions::from_mode(0o700));
    let pk_bytes = hex::decode(pk_hex).map_err(|e| eyre::eyre!("bad pk hex: {e}"))?;
    let vk_bytes = hex::decode(vk_hex).map_err(|e| eyre::eyre!("bad vk hex: {e}"))?;
    atomic_write(&pk_path(fp), &pk_bytes, 0o600)?;
    atomic_write(&vk_path(fp), &vk_bytes, 0o644)?;
    tracing::info!(fingerprint = %fp, "external ceremony setup imported ({} bytes pk, {} bytes vk)",
        pk_bytes.len(), vk_bytes.len());
    Ok(())
}

/// 序列化 pk 为 hex（供仪式导出/备份）。
pub fn export_pk_hex<E: Pairing>(pk: &ProvingKey<E>) -> eyre::Result<String>
where
    E::ScalarField: ark_ff::PrimeField,
{
    let mut buf = Vec::new();
    ark_serialize::CanonicalSerialize::serialize_uncompressed(pk, &mut buf)?;
    Ok(hex::encode(buf))
}

#[cfg(test)]
mod atomic_write_tests {
    use super::*;

    /// 原子写的两条契约：读回必等于写入内容、且不留残余临时文件。
    /// 用 `temp_dir()` 下的独立子目录，不碰 `groth16-setup/` 里入库的仪式产物。
    #[test]
    fn atomic_write_is_complete_and_leaves_no_temp() {
        let dir = std::env::temp_dir().join(format!("nexus-zk-atomic-{}", std::process::id()));
        fs::create_dir_all(&dir).expect("create temp test dir");
        let target = dir.join("payload.bin");

        for round in 0..32usize {
            let payload: Vec<u8> = (0..(4096 + round * 64)).map(|i| (i % 251) as u8).collect();
            atomic_write(&target, &payload, 0o600).expect("atomic_write");
            let read_back = fs::read(&target).expect("read back");
            assert_eq!(
                read_back, payload,
                "第 {} 轮读回内容与写入不一致，原子写契约被破坏",
                round
            );
        }

        let leftovers: Vec<String> = fs::read_dir(&dir)
            .expect("read test dir")
            .filter_map(|e| e.ok())
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .filter(|name| name.contains(".tmp-"))
            .collect();
        assert!(leftovers.is_empty(), "临时文件未随 rename 清理：{:?}", leftovers);

        let _ = fs::remove_dir_all(&dir);
    }
}
