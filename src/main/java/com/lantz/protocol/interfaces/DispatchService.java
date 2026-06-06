package com.lantz.protocol.interfaces;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;

/**
 * Contract for routing a prompt to the appropriate agent and returning the response.
 *
 * <p>This interface is the boundary between generic protocol services
 * (Anthropic, OpenAI, Ollama) and the cluster-specific routing implementation.
 * Services that will move to {@code com.lantz:mcpserver} depend on this interface;
 * {@link com.lantz.airouter.service.ClusterService} is the private-cluster implementation.</p>
 */
@ConditionalOnMissingClass("com.lantz.protocol.DispatchService")
public interface DispatchService {

    /**
     * Routes a prompt to the appropriate agent based on the model hint and
     * returns the text response.
     *
     * @param prompt    the user prompt
     * @param modelHint optional model or alias from the request (may be {@code null})
     * @param sessionId optional session identifier for memory continuity
     * @return the agent's text response
     */
    String dispatch(String prompt, String modelHint, String sessionId);
}
