package com.harnex.application.agent;
import org.springframework.stereotype.Service;
import com.harnex.config.ProjectRuntime;
import com.harnex.moa.MixtureOfAgentsService;
import com.harnex.subagent.SubAgentExecutor;
import com.harnex.subagent.SubAgentExecutor.DelegateRequest;
import com.harnex.subagent.SubAgentExecutor.SubAgentResult;
/** Public auxiliary calls cannot inherit an internal parent's identity, recursion depth or budget. */
@Service @ProjectRuntime
public final class ExternalAgentCommands {
    private final MixtureOfAgentsService moa;
    private final SubAgentExecutor sub;
    public ExternalAgentCommands(MixtureOfAgentsService moa, SubAgentExecutor sub) { this.moa = moa; this.sub = sub; }
    public MixtureOfAgentsService.MoAResult moa(String prompt) { return moa.invoke(prompt); }
    public SubAgentResult delegate(DelegateRequest request) {
        request.setParentThreadId(null); request.setParentBudget(null); request.setDepth(0);
        return sub.delegate(request);
    }
}
