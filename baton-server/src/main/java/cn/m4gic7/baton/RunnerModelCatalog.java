package cn.m4gic7.baton;

import lombok.Data;

import java.util.List;

/** 当前 Runner 可用的模型目录及目录读取错误（若有）。 */
@Data
public class RunnerModelCatalog {
    /** 成功读取到的可见模型；失败时通常为空列表。 */
    private final List<RunnerModel> models;
    /** 目录查询错误说明；查询成功时为 null。 */
    private final String error;

    public RunnerModelCatalog(List<RunnerModel> models, String error) {
        this.models = models;
        this.error = error;
    }
}
