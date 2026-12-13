package cn.jia.agent.entity;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;

@Data
public class AgentStatusDTO implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L;

    public record ModelReport(String model, String revision, String status) { }
    @com.fasterxml.jackson.annotation.JsonIgnore
    private ModelReport modelReport;
    private String status;
    private String currentTaskId;
    private String currentTaskTitle;
    private String errorMessage;
}
