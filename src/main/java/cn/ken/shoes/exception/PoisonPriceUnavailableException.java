package cn.ken.shoes.exception;

/**
 * 得物查价技术失败（限流、鉴权过期、网络错误等），不代表货号无价。
 * <p>
 * 调用方必须把它与“得物无价”区分开：不能据此缓存无价、清库存或下架。
 */
public class PoisonPriceUnavailableException extends RuntimeException {

    public PoisonPriceUnavailableException(String modelNo) {
        super("得物查价失败: " + modelNo);
    }
}
