package cn.m4gic7.baton;

import lombok.Data;

import java.util.List;

/** Runner 支持的一个模型，以及该模型声明的推理等级选项。 */
@Data
public class RunnerModel {
    /** 提交执行时使用的模型标识符。 */
    private final String id;
    /** 面向 UI 展示的模型名称。 */
    private final String label;
    /** 该模型支持的推理等级标识符列表。 */
    private final List<String> efforts;

    public RunnerModel(String id, String label, List<String> efforts) {
        this.id = id;
        this.label = label;
        this.efforts = efforts;
    }
}
