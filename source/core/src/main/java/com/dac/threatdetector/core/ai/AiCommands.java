package com.dac.threatdetector.core.ai;

import com.dac.threatdetector.core.ai.AiTypes.AiStatus;
import com.dac.threatdetector.core.ai.AiTypes.ModelList;
import com.dac.threatdetector.core.ai.AiTypes.Overview;
import com.dac.threatdetector.core.ai.AiTypes.OverviewRequest;
import com.dac.threatdetector.core.ai.AiTypes.SettingsPatch;
import com.dac.threatdetector.core.ai.AiTypes.TestResult;

/** Thin command surface; bridge maps these to ai_* command names. */
public final class AiCommands {
    private final AiService service;

    public AiCommands(AiService service) {
        this.service = service;
    }

    public AiStatus aiGetStatus() {
        return service.getStatus();
    }

    public AiStatus aiSaveSettings(SettingsPatch patch) {
        return service.saveSettings(patch);
    }

    public void aiClearKey(String provider) {
        service.clearKey(provider);
    }

    public TestResult aiTestConnection(String provider) {
        return service.testConnection(provider);
    }

    public ModelList aiListModels(String provider) {
        return service.listModelsFor(provider);
    }

    public Overview aiOverview(OverviewRequest request) {
        return service.overview(request);
    }
}
