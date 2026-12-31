import { useState } from "react";
import { useQueryClient } from "@tanstack/react-query";

import { api, apiErrorMessage } from "../api/client";
import { DemoDashboard } from "../components/dashboard/DemoDashboard";
import { HistoryNotice } from "../components/dashboard/HistoryNotice";
import { StaleDataBanner } from "../components/dashboard/StaleDataBanner";
import { ErrorState } from "../components/ui/ErrorState";
import { LoadingState } from "../components/ui/LoadingState";
import { PageHeader } from "../components/ui/PageHeader";
import { useDashboardData } from "../hooks/useDashboardData";

export function OverviewPage() {
  const queryClient = useQueryClient();
  const {
    gatewayAdaptiveQuery,
    decisionLogQuery,
    demoSceneQuery,
    historyQuery,
  } = useDashboardData();
  const [sceneError, setSceneError] = useState<string | null>(null);
  const status = gatewayAdaptiveQuery.data;
  const isInitialLoading = gatewayAdaptiveQuery.isPending && !status;
  const isFullyOffline = gatewayAdaptiveQuery.isError && !status;

  async function refreshLive() {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: ["gateway-adaptive-status"] }),
      queryClient.invalidateQueries({ queryKey: ["gateway-decision-log"] }),
      queryClient.invalidateQueries({ queryKey: ["gateway-demo-scene"] }),
    ]);
  }

  async function onStartScene(sceneId: string, targetId: number) {
    setSceneError(null);
    try {
      await api.startDemoScene(sceneId, targetId);
      await refreshLive();
    } catch (error) {
      setSceneError(apiErrorMessage(error));
    }
  }

  async function onStopScene() {
    setSceneError(null);
    try {
      await api.stopDemoScene();
      await refreshLive();
    } catch (error) {
      setSceneError(apiErrorMessage(error));
    }
  }

  if (isInitialLoading) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="Guided demo"
          title="Adaptive Rate Limiter"
          description="Live dashboard driven by real gateway traffic."
        />
        <LoadingState />
      </div>
    );
  }

  if (isFullyOffline) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="Guided demo"
          title="Adaptive Rate Limiter"
          description="Live dashboard driven by real gateway traffic."
        />
        <ErrorState
          title="Backend offline"
          message={apiErrorMessage(gatewayAdaptiveQuery.error)}
          onRetry={() => void gatewayAdaptiveQuery.refetch()}
          isRetrying={gatewayAdaptiveQuery.isFetching}
        />
      </div>
    );
  }

  return (
    <div className="space-y-5">
      <PageHeader
        eyebrow="Guided demo"
        title="Adaptive Rate Limiter"
        description="Real gateway traffic, live limits, ML detection and a persisted decision log. Auto-refreshes every few seconds."
      />

      <StaleDataBanner
        dataUpdatedAt={gatewayAdaptiveQuery.dataUpdatedAt}
        isError={gatewayAdaptiveQuery.isError}
      />

      <DemoDashboard
        status={status}
        initialLimit={status?.initialLimit ?? 60}
        decisionLog={decisionLogQuery.data ?? []}
        scene={demoSceneQuery.data}
        sceneError={sceneError}
        onStartScene={(sceneId, targetId) => void onStartScene(sceneId, targetId)}
        onStopScene={() => void onStopScene()}
      />

      <HistoryNotice historyQuery={historyQuery} />
    </div>
  );
}
