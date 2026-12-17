package cn.jia.agent.entity;

import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.util.List;

@Data
public class AgentRuntimeDTO implements Serializable {
    /** Operator-configured target, not a claim about the model used by an execution. */
    private String configuredModel;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String configuredModelRevision;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String modelTransitionStatus;
    private String platformHostingAmountWen;
    private String platformHostingPlanVersion;
    private String platformHostingPeriodSeconds;

    @Serial
    private static final long serialVersionUID = 1L;

    private String agentId;
    /** Persistent marketplace CAS token; absent when target cannot be proved purchasable. */
    private String version;
    private String name;
    private String avatar;
    private String ownerJiacn;
    private String personaCode;
    private String personaName;
    private String title;
    private String starName;
    private Integer rankNo;
    private String visualConfig;
    private Boolean systemAgent;
    private Boolean bound;
    private Boolean boundToMe;
    private Boolean canBind;
    private Boolean canOperate;
    private List<String> abilities;
    private String status;
    private String endpoint;
    /** Latest reported default execution model; null means not reported, not free. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String executionModel;
    private String currentTaskId;
    private String currentTaskTitle;
    private Long lastSeenAt;
    private String errorMessage;
    private AgentStatsDTO stats;

    /** Live status only, without loading catalog, capabilities or historical task stats. */
    public static AgentRuntimeDTO presence(AgentRuntimeEntity entity) {
        AgentRuntimeDTO dto = new AgentRuntimeDTO();
        dto.setAgentId(entity.getAgentId());
        dto.setName(entity.getName());
        dto.setAvatar(entity.getAvatar());
        dto.setPersonaCode(entity.getPersonaCode());
        dto.setPersonaName(entity.getPersonaName());
        dto.setStatus(entity.getStatus());
        dto.setCurrentTaskId(entity.getCurrentTaskId());
        dto.setCurrentTaskTitle(entity.getCurrentTaskTitle());
        dto.setEndpoint(entity.getEndpoint());
        dto.setLastSeenAt(entity.getLastSeenAt());
        dto.setErrorMessage(entity.getErrorMessage());
        return dto;
    }
}
