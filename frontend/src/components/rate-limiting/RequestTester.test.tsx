import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { ApiError } from "../../api/client";
import type { DemoResponse } from "../../api/types";
import { RequestTester } from "./RequestTester";

function demoResponse(overrides: Partial<DemoResponse> = {}): DemoResponse {
  return {
    status: 200,
    statusText: "OK",
    ok: true,
    body: '{"message":"ok"}',
    contentType: "application/json",
    latencyMs: 12,
    rateLimitLimit: "5",
    rateLimitRemaining: "4",
    retryAfter: null,
    ...overrides,
  };
}

function fillForm(clientId: string, requestCount: string, apiKey?: string) {
  fireEvent.change(screen.getByLabelText("Client ID"), {
    target: { value: clientId },
  });
  fireEvent.change(screen.getByLabelText("Request count"), {
    target: { value: requestCount },
  });
  if (apiKey !== undefined) {
    fireEvent.change(screen.getByLabelText("API key"), {
      target: { value: apiKey },
    });
  }
}

describe("RequestTester", () => {
  it("uses a password field for the API key and target choices from existing targets", () => {
    render(
      <RequestTester
        targets={[
          { id: 3, name: "Payments API" },
          { id: 2, name: "Orders API" },
        ]}
      />,
    );

    expect(screen.getByLabelText("API key")).toHaveAttribute("type", "password");
    const targetField = screen.getByLabelText("Target ID");
    expect(targetField.tagName).toBe("SELECT");
    expect(targetField).toHaveValue("2");
    expect(
      within(targetField)
        .getAllByRole("option")
        .map((option) => option.textContent),
    ).toEqual(["Orders API (2)", "Payments API (3)"]);
  });

  it("rejects invalid inputs before sending requests", () => {
    const sendRequest = vi.fn();
    render(
      <RequestTester sendRequest={sendRequest} />,
    );

    fillForm("invalid client id", "0", "secret-key");
    fireEvent.click(screen.getByRole("button", { name: "Run test" }));

    expect(screen.getByText("Check the test inputs")).toBeInTheDocument();
    expect(
      screen.getByText(/Client ID must be 1-64 characters/i),
    ).toBeInTheDocument();
    expect(sendRequest).not.toHaveBeenCalled();
  });

  it("requires an API key before sending requests", () => {
    const sendRequest = vi.fn();
    render(<RequestTester sendRequest={sendRequest} />);

    fillForm("externalclienta", "1");
    fireEvent.click(screen.getByRole("button", { name: "Run test" }));

    expect(screen.getByText("Check the test inputs")).toBeInTheDocument();
    expect(
      screen.getByText(/Enter the API key registered for this client ID/i),
    ).toBeInTheDocument();
    expect(sendRequest).not.toHaveBeenCalled();
  });

  it("clears the entered API key after starting a run and never displays it", async () => {
    const sendRequest = vi.fn().mockResolvedValue(demoResponse());

    render(<RequestTester defaultTargetId={34} defaultClientId="externalclienta" sendRequest={sendRequest} />);

    fireEvent.change(screen.getByLabelText("Target ID"), { target: { value: "34" } });
    fillForm("keyed-client", "1", "secret-key");
    fireEvent.click(screen.getByRole("button", { name: "Run test" }));

    await waitFor(() => {
      expect(sendRequest).toHaveBeenCalledWith(
        34,
        "keyed-client",
        "secret-key",
        expect.any(AbortSignal),
      );
    });
    expect(screen.getByLabelText("API key")).toHaveValue("");
    expect(screen.queryByText("secret-key")).not.toBeInTheDocument();
  });

  it("separates actual 200 and 429 responses and shows headers and bodies", async () => {
    const sendRequest = vi
      .fn()
      .mockResolvedValueOnce(
        demoResponse({
          body: '{"message":"first"}',
          rateLimitRemaining: "4",
        }),
      )
      .mockResolvedValueOnce(
        demoResponse({
          body: '{"message":"second"}',
          rateLimitRemaining: "3",
        }),
      )
      .mockResolvedValueOnce(
        demoResponse({
          status: 429,
          statusText: "Too Many Requests",
          ok: false,
          body: '{"message":"slow down"}',
          rateLimitRemaining: "0",
          retryAfter: "1",
          latencyMs: 9,
        }),
      );

    render(<RequestTester sendRequest={sendRequest} />);

    fillForm("phase1-test", "3", "secret-key");
    fireEvent.click(screen.getByRole("button", { name: "Run test" }));

    await waitFor(() => {
      expect(screen.getByTestId("request-tester-allowed")).toHaveTextContent(
        "2",
      );
    });
    expect(
      screen.getByTestId("request-tester-rejected"),
    ).toHaveTextContent("1");
    expect(screen.getByTestId("request-tester-failed")).toHaveTextContent("0");
    expect(screen.getByTestId("request-tester-other")).toHaveTextContent("0");
    expect(sendRequest).toHaveBeenCalledTimes(3);
    expect(sendRequest.mock.calls[0]?.[0]).toBe(2);
    expect(sendRequest.mock.calls[0]?.[1]).toBe("phase1-test");

    const allowedRow = screen.getByTestId("request-result-1");
    expect(
      within(allowedRow).getByText("200 — Allowed"),
    ).toHaveClass("border-emerald-200");
    const rejectedRow = screen.getByTestId("request-result-3");
    expect(
      within(rejectedRow).getByText("429 — Blocked"),
    ).toHaveClass("border-amber-200");
    expect(within(rejectedRow).getByText("9 ms")).toBeInTheDocument();
    expect(within(rejectedRow).getByText("0")).toBeInTheDocument();
    expect(within(rejectedRow).getByText("1")).toBeInTheDocument();

    fireEvent.click(within(rejectedRow).getByText("View body"));
    expect(
      within(rejectedRow).getByText(/"message": "slow down"/),
    ).toBeInTheDocument();
  });

  it("shows loading progress and reports network failures", async () => {
    let resolveRequest: (value: DemoResponse) => void = () => {};
    const sendRequest = vi.fn(
      () =>
        new Promise<DemoResponse>((resolve) => {
          resolveRequest = resolve;
        }),
    );

    render(<RequestTester sendRequest={sendRequest} />);

    fillForm("phase1-loading", "1", "secret-key");
    fireEvent.click(screen.getByRole("button", { name: "Run test" }));

    expect(
      await screen.findByText(/Sending request 1 of 1/i),
    ).toBeInTheDocument();

    resolveRequest(demoResponse());

    await waitFor(() => {
      expect(screen.queryByText(/Sending request/i)).not.toBeInTheDocument();
    });
    expect(screen.getByText("200 — Allowed")).toBeInTheDocument();
  });

  it("shows exact 401, 403 and 5xx result states with configuration guidance", async () => {
    const sendRequest = vi
      .fn()
      .mockResolvedValueOnce(
        demoResponse({
          status: 401,
          statusText: "Unauthorized",
          ok: false,
          body: '{"message":"Client id is not trusted. Provide a valid API key."}',
        }),
      )
      .mockResolvedValueOnce(
        demoResponse({
          status: 403,
          statusText: "Forbidden",
          ok: false,
          body: '{"message":"Forbidden"}',
        }),
      )
      .mockResolvedValueOnce(
        demoResponse({
          status: 503,
          statusText: "Service Unavailable",
          ok: false,
          body: '{"message":"Unavailable"}',
        }),
      );

    render(<RequestTester sendRequest={sendRequest} />);

    fillForm("externalclienta", "3", "secret-key");
    fireEvent.click(screen.getByRole("button", { name: "Run test" }));

    await waitFor(() => {
      expect(screen.getByTestId("request-result-3")).toBeInTheDocument();
    });
    expect(
      within(screen.getByTestId("request-result-1")).getByText(/401.*Wrong key/),
    ).toHaveClass("border-rose-200");
    expect(
      within(screen.getByTestId("request-result-2")).getByText(/403.*Request denied/),
    ).toBeInTheDocument();
    expect(
      within(screen.getByTestId("request-result-3")).getByText(/5xx.*Gateway or upstream error/),
    ).toBeInTheDocument();
    expect(screen.getByText(/client ID or API key was rejected/i)).toBeInTheDocument();
    expect(
      screen.getByText(/upstream target or a gateway policy rejected/i),
    ).toBeInTheDocument();
    expect(screen.getByTestId("request-tester-other")).toHaveTextContent("3");
    expect(screen.queryByText("secret-key")).not.toBeInTheDocument();
  });

  it("reports a network failure without fabricating an HTTP response", async () => {
    const sendRequest = vi
      .fn()
      .mockRejectedValue(new ApiError("Network request failed.", "/gateway/1/"));

    render(<RequestTester sendRequest={sendRequest} />);

    fillForm("phase1-offline", "1", "secret-key");
    fireEvent.click(screen.getByRole("button", { name: "Run test" }));

    await waitFor(() => {
      expect(screen.getByTestId("request-tester-failed")).toHaveTextContent(
        "1",
      );
    });
    expect(screen.getByText("Network failure")).toBeInTheDocument();
    expect(
      screen.getByText(/The backend could not be reached/i),
    ).toBeInTheDocument();
    expect(
      screen.getByTestId("request-tester-allowed"),
    ).toHaveTextContent("0");
    expect(
      screen.getByTestId("request-tester-rejected"),
    ).toHaveTextContent("0");
  });
});
