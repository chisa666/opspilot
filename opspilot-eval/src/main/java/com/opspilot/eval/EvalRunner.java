package com.opspilot.eval;

import com.opspilot.eval.model.EvalCase;
import com.opspilot.eval.model.EvalSummary;

import java.util.List;

/**
 * Contract for executing automated evaluation suites (implemented in Milestone 5).
 */
public interface EvalRunner {
    EvalSummary runSuite(String suiteName, String modeTag, List<EvalCase> cases);
}
