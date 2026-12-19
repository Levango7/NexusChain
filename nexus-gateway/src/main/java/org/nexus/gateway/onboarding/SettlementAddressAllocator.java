package org.nexus.gateway.onboarding;

/**
 * 商户结算地址分配器抽象。
 *
 * <p>真实实现应调用钱包服务为商户分配可签名的 NEX 地址；当前钱包服务尚未提供该接口，
 * 因此默认模式为 DISABLED（fail-closed，不生成假地址）。模拟实现仅允许在
 * dev/test/local/sandbox profile 下显式开启，生成格式合法但无对应私钥的地址。</p>
 */
public interface SettlementAddressAllocator {

    /**
     * 为商户分配结算地址。
     *
     * @param applicationId 入驻申请 ID（稳定种子）
     * @param merchantCode  商户编码（唯一）
     * @return 可解析的 NEX 地址
     * @throws IllegalStateException 未配置真实分配器或模拟模式不允许时
     */
    String allocate(Long applicationId, String merchantCode);
}
