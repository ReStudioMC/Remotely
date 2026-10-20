package redxax.oxy.remotely.agent;

import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentTask;

public record AgentTaskView(String id, String capabilityId, String targetId, String mutationId, String generation,
                            AgentTask.State state, double progress, String message, boolean cancellable,
                            boolean recoverable, AgentResult result) {
    public static AgentTaskView of(AgentTask task) {
        synchronized (task) {
            return new AgentTaskView(task.id(), task.capabilityId(), task.targetId(), task.mutationId(), task.generation(),
                    task.state(), task.progress(), task.message(), task.cancellationSupported() && task.state() == AgentTask.State.RUNNING,
                    task.recoverable(), task.result());
        }
    }
}
