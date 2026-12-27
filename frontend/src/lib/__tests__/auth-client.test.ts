import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiBoundaryError, getSafeInternalRedirect } from "@/lib/api-boundary";
import { SmartCampusAuthClient } from "@/lib/auth-client";

const SAMPLE_STUDENT = {
  id: "11111111-1111-1111-1111-111111111111",
  email: "student.demo@smartcampus.test",
  fullName: "Étudiant Démo",
  role: "STUDENT" as const,
  active: true,
  createdAt: "2027-01-01T08:00:00Z",
};

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

afterEach(() => {
  window.localStorage.clear();
  window.sessionStorage.clear();
});

describe("getSafeInternalRedirect", () => {
  it("autorise uniquement les routes internes relatives sûres", () => {
    expect(getSafeInternalRedirect("/")).toBe("/");
    expect(getSafeInternalRedirect("/admin")).toBe("/admin");
    expect(getSafeInternalRedirect("/rooms/rm-101")).toBe("/rooms/rm-101");
    expect(getSafeInternalRedirect("/reservations?status=CONFIRMED")).toBe(
      "/reservations?status=CONFIRMED"
    );
  });

  it("rejette les redirections externes, protocol-relative ou boucles /login", () => {
    expect(getSafeInternalRedirect("//evil.example")).toBe("/");
    expect(getSafeInternalRedirect("https://evil.example/admin")).toBe("/");
    expect(getSafeInternalRedirect("http://localhost:9999")).toBe("/");
    expect(getSafeInternalRedirect("/\\evil.example")).toBe("/");
    expect(getSafeInternalRedirect("javascript:alert(1)")).toBe("/");
    expect(getSafeInternalRedirect("/login")).toBe("/");
    expect(getSafeInternalRedirect("/login?next=/admin")).toBe("/");
    expect(getSafeInternalRedirect(null)).toBe("/");
  });
});

describe("SmartCampusAuthClient — mode opaque (défaut Spring Boot)", () => {
  it("connecte via POST /api/auth/login sans /csrf ni /refresh et ne persiste rien dans le stockage navigateur", async () => {
    const calls: { url: string; method: string; auth: string | null }[] = [];
    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const headers = new Headers(init?.headers);
      calls.push({ url, method: init?.method ?? "GET", auth: headers.get("Authorization") });

      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "opaque-token-123",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T16:00:00Z",
          user: SAMPLE_STUDENT,
        });
      }
      if (url.endsWith("/api/auth/me")) {
        expect(headers.get("Authorization")).toBe("Bearer opaque-token-123");
        return jsonResponse(SAMPLE_STUDENT);
      }
      if (url.endsWith("/api/auth/logout")) {
        expect(headers.get("Authorization")).toBe("Bearer opaque-token-123");
        return new Response(null, { status: 204 });
      }
      return jsonResponse({ message: "Unexpected" }, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });

    const loginRes = await client.login({
      email: "student.demo@smartcampus.test",
      password: "SyntheticPassword1!",
    });
    expect(loginRes.user.role).toBe("STUDENT");
    expect(client.hasActiveToken()).toBe(true);
    expect(window.localStorage.length).toBe(0);
    expect(window.sessionStorage.length).toBe(0);

    const me = await client.fetchCurrentUser();
    expect(me.fullName).toBe("Étudiant Démo");

    await client.logout();
    expect(client.hasActiveToken()).toBe(false);

    // Aucun appel CSRF ni refresh en mode opaque
    expect(calls.some((c) => c.url.includes("/csrf") || c.url.includes("/refresh"))).toBe(false);

    // Après déconnexion, /me échoue immédiatement en 401 localement
    await expect(client.fetchCurrentUser()).rejects.toMatchObject({
      status: 401,
      code: "SESSION_EXPIRED",
    });
  });

  it("détecte l'expiration locale du jeton et invalide la session", async () => {
    let currentTime = Date.parse("2027-01-04T08:00:00Z");
    const fetchMock = vi.fn<typeof fetch>(async () =>
      jsonResponse({
        token: "opaque-expiring",
        tokenType: "Bearer",
        expiresAt: "2027-01-04T09:00:00Z",
        user: SAMPLE_STUDENT,
      })
    );

    const client = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => currentTime,
    });

    await client.login({ email: SAMPLE_STUDENT.email, password: "SyntheticPassword1!" });
    expect(client.hasActiveToken()).toBe(true);

    currentTime = Date.parse("2027-01-04T09:00:01Z");
    expect(client.hasActiveToken()).toBe(false);
    await expect(client.fetchCurrentUser()).rejects.toMatchObject({
      status: 401,
      code: "SESSION_EXPIRED",
    });
  });

  it("conserve la session active en cas de 403 sur une route admin et ferme la session sur 401", async () => {
    let adminStatus = 403;
    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "opaque-student-token",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T16:00:00Z",
          user: SAMPLE_STUDENT,
        });
      }
      if (url.endsWith("/api/admin/rooms")) {
        if (adminStatus === 403) {
          return jsonResponse(
            {
              status: 403,
              error: "Forbidden",
              message: "Accès refusé : vous n'avez pas les droits nécessaires.",
            },
            403
          );
        }
        return jsonResponse({ status: 401, message: "Session expirée." }, 401);
      }
      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });

    await client.login({ email: SAMPLE_STUDENT.email, password: "SyntheticPassword1!" });

    await expect(client.verifyAdminReadAccess()).rejects.toMatchObject({
      status: 403,
      code: "FORBIDDEN",
    });
    // La session reste intacte après un 403 !
    expect(client.hasActiveToken()).toBe(true);

    adminStatus = 401;
    await expect(client.verifyAdminReadAccess()).rejects.toMatchObject({
      status: 401,
      code: "SESSION_EXPIRED",
    });
    expect(client.hasActiveToken()).toBe(false);
  });

  it("empêche une réponse de login tardive de restaurer une session après déconnexion", async () => {
    let resolveLogin!: (value: Response) => void;
    const fetchMock = vi.fn<typeof fetch>(
      () =>
        new Promise<Response>((resolve) => {
          resolveLogin = resolve;
        })
    );

    const client = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });

    const loginPromise = client.login({
      email: SAMPLE_STUDENT.email,
      password: "SyntheticPassword1!",
    });

    // Déconnexion déclenchée avant le retour du serveur
    await client.logout();

    resolveLogin(
      jsonResponse({
        token: "late-token-should-be-discarded",
        tokenType: "Bearer",
        expiresAt: "2027-01-04T16:00:00Z",
        user: SAMPLE_STUDENT,
      })
    );

    await expect(loginPromise).rejects.toBeInstanceOf(ApiBoundaryError);
    expect(client.hasActiveToken()).toBe(false);
  });

  it("mappe proprement une panne réseau et une erreur serveur 500", async () => {
    const networkClient = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: vi.fn<typeof fetch>(async () => {
        throw new TypeError("Failed to fetch");
      }),
    });
    await expect(
      networkClient.login({ email: SAMPLE_STUDENT.email, password: "SyntheticPassword1!" })
    ).rejects.toMatchObject({ code: "NETWORK_ERROR" });

    const serverErrorClient = new SmartCampusAuthClient({
      protocol: "opaque",
      fetchImpl: vi.fn<typeof fetch>(async () => jsonResponse({ message: "Boom" }, 500)),
    });
    await expect(
      serverErrorClient.login({ email: SAMPLE_STUDENT.email, password: "SyntheticPassword1!" })
    ).rejects.toMatchObject({ status: 500, code: "SERVER_ERROR" });
  });
});

describe("SmartCampusAuthClient — mode JWT (simulation contractuelle)", () => {
  it("applique CSRF, single-flight refresh, au plus 1 retry GET, jamais de refresh sur 403 ni de rejeu mutation", async () => {
    let refreshCount = 0;
    let meAttempts = 0;
    let mutationAttempts = 0;

    const fetchMock = vi.fn<typeof fetch>(async (input, init) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      const headers = new Headers(init?.headers);

      if (url.endsWith("/api/auth/csrf")) {
        expect(init?.credentials).toBe("include");
        return jsonResponse({
          headerName: "X-XSRF-TOKEN",
          parameterName: "_csrf",
          token: "xsrf-token-abc",
        });
      }

      if (url.endsWith("/api/auth/login")) {
        expect(headers.get("X-XSRF-TOKEN")).toBe("xsrf-token-abc");
        expect(init?.credentials).toBe("include");
        return jsonResponse({
          token: "jwt-access-v1",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T08:15:00Z",
          user: SAMPLE_STUDENT,
        });
      }

      if (url.endsWith("/api/auth/refresh")) {
        expect(headers.get("X-XSRF-TOKEN")).toBe("xsrf-token-abc");
        expect(init?.credentials).toBe("include");
        refreshCount += 1;
        await new Promise((r) => setTimeout(r, 15));
        return jsonResponse({
          token: `jwt-access-v${refreshCount + 1}`,
          tokenType: "Bearer",
          expiresAt: "2027-01-04T08:30:00Z",
          user: SAMPLE_STUDENT,
        });
      }

      if (url.endsWith("/api/auth/me")) {
        meAttempts += 1;
        if (headers.get("Authorization") === "Bearer jwt-access-v1") {
          return jsonResponse({ message: "JWT expiré" }, 401);
        }
        return jsonResponse(SAMPLE_STUDENT);
      }

      if (url.endsWith("/api/admin/rooms")) {
        return jsonResponse({ message: "Accès refusé" }, 403);
      }

      if (url.endsWith("/api/reservations") && method === "POST") {
        mutationAttempts += 1;
        return jsonResponse({ message: "Expiré" }, 401);
      }

      if (url.endsWith("/api/auth/logout")) {
        expect(headers.get("X-XSRF-TOKEN")).toBe("xsrf-token-abc");
        return new Response(null, { status: 204 });
      }

      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "jwt",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });

    await client.login({ email: SAMPLE_STUDENT.email, password: "SyntheticPassword1!" });

    // Deux lectures simultanées frappent 401 -> UN SEUL refresh exécuté (single-flight)
    const [u1, u2] = await Promise.all([client.fetchCurrentUser(), client.fetchCurrentUser()]);
    expect(u1.id).toBe(SAMPLE_STUDENT.id);
    expect(u2.id).toBe(SAMPLE_STUDENT.id);
    expect(refreshCount).toBe(1);
    expect(meAttempts).toBe(4); // 2 initiaux (401) + 2 reprises (200)

    // 403 ne déclenche JAMAIS de refresh et garde la session active
    await expect(client.verifyAdminReadAccess()).rejects.toMatchObject({
      status: 403,
      code: "FORBIDDEN",
    });
    expect(refreshCount).toBe(1);
    expect(client.hasActiveToken()).toBe(true);

    // Une mutation métier sur 401 n'est JAMAIS rejouée automatiquement
    await expect(
      client.authenticatedRequest("/api/reservations", {
        method: "POST",
        body: JSON.stringify({ roomId: "rm-1", startAt: "2027-01-05T08:00:00Z" }),
      })
    ).rejects.toMatchObject({ status: 401, code: "SESSION_EXPIRED" });
    expect(mutationAttempts).toBe(1);
    expect(refreshCount).toBe(1);
  });

  it("ne boucle jamais si /me renvoie encore 401 après un refresh réussi", async () => {
    let refreshCalls = 0;
    const fetchMock = vi.fn<typeof fetch>(async (input) => {
      const url = String(input);
      if (url.endsWith("/api/auth/csrf")) {
        return jsonResponse({ headerName: "X-XSRF-TOKEN", parameterName: "_csrf", token: "t1" });
      }
      if (url.endsWith("/api/auth/login")) {
        return jsonResponse({
          token: "jwt-1",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T08:15:00Z",
          user: SAMPLE_STUDENT,
        });
      }
      if (url.endsWith("/api/auth/refresh")) {
        refreshCalls += 1;
        return jsonResponse({
          token: "jwt-2",
          tokenType: "Bearer",
          expiresAt: "2027-01-04T08:30:00Z",
          user: SAMPLE_STUDENT,
        });
      }
      if (url.endsWith("/api/auth/me")) {
        return jsonResponse({ message: "Toujours refusé" }, 401);
      }
      return jsonResponse({}, 404);
    });

    const client = new SmartCampusAuthClient({
      protocol: "jwt",
      fetchImpl: fetchMock,
      now: () => Date.parse("2027-01-04T08:00:00Z"),
    });

    await client.login({ email: SAMPLE_STUDENT.email, password: "SyntheticPassword1!" });
    await expect(client.fetchCurrentUser()).rejects.toMatchObject({
      status: 401,
      code: "SESSION_EXPIRED",
    });
    expect(refreshCalls).toBe(1);
    expect(client.hasActiveToken()).toBe(false);
  });
});
