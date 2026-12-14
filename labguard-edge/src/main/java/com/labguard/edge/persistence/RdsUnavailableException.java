package com.labguard.edge.persistence;

/** 历史查询在 RDS 关闭或连接不可用时抛出的业务异常，由接口层统一映射为 HTTP 503。 */
public class RdsUnavailableException extends RuntimeException {

    private final String code;

    public RdsUnavailableException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
