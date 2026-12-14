package com.labguard.edge.audit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** OBS 归档配置；enabled=false 时由本地文件归档接管。 */
@ConfigurationProperties(prefix = "labguard.obs")
public class ObsProperties {

    private boolean enabled = false;
    private String endpoint = "";
    private String ak = "";
    private String sk = "";
    private String bucket = "";
    private String prefix = "labguard/audit/";
    private String localDir = "data/archive";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getAk() {
        return ak;
    }

    public void setAk(String ak) {
        this.ak = ak;
    }

    public String getSk() {
        return sk;
    }

    public void setSk(String sk) {
        this.sk = sk;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public String getPrefix() {
        return prefix;
    }

    public void setPrefix(String prefix) {
        this.prefix = prefix;
    }

    public String getLocalDir() {
        return localDir;
    }

    public void setLocalDir(String localDir) {
        this.localDir = localDir;
    }
}
