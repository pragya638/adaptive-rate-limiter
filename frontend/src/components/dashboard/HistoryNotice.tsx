import type { UseQueryResult } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";

import { apiErrorMessage } from "../../api/client";
import type { DashboardHistory } from "../../api/types";
import { Notice } from "../ui/Notice";

export function HistoryNotice({
  historyQuery,
}: {
  historyQuery: UseQueryResult<DashboardHistory, Error>;
}) {
  if (historyQuery.isError) {
    return (
      <Notice tone="danger" title="Server history unavailable">
        <p>
          {apiErrorMessage(historyQuery.error)} Charts and tables below may be
          empty because retained history could not be loaded.
        </p>
        <button
          type="button"
          onClick={() => void historyQuery.refetch()}
          disabled={historyQuery.isFetching}
          className="mt-2 inline-flex items-center gap-1.5 rounded-md border border-rose-300 bg-white px-2 py-1 font-semibold text-rose-700 disabled:cursor-not-allowed disabled:opacity-60"
        >
          <RefreshCw
            aria-hidden="true"
            className={`h-3.5 w-3.5 ${historyQuery.isFetching ? "animate-spin" : ""}`}
          />
          Retry history
        </button>
      </Notice>
    );
  }

  if (historyQuery.isPending || !historyQuery.data) {
    return (
      <Notice tone="info" title="Loading server history">
        The dashboard is requesting the backend's retained observations.
      </Notice>
    );
  }

  return null;
}
