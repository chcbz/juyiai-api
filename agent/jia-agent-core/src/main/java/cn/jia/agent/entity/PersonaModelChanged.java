package cn.jia.agent.entity;

/** Post-commit wakeup only. The model must be read again under the Runtime fence. */
public record PersonaModelChanged(String tenantId, String clientId, String personaCode) { }
