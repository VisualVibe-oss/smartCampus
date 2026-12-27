import { NextRequest, NextResponse } from "next/server";

export type UserRole = "STUDENT" | "STAFF" | "ADMIN";

const AUTH_COOKIE = "smartcampus_token";
const ROLE_COOKIE = "smartcampus_role";

/**
 * Route guard RBAC.
 * - /admin/** : réservé au rôle ADMIN.
 * - STUDENT et STAFF ont le même accès aux pages ordinaires.
 * L'interface n'est pas une protection suffisante : le backend applique aussi
 * les règles Spring Security sur /api/admin/**.
 */
export function middleware(request: NextRequest) {
  const { pathname } = request.nextUrl;

  if (!pathname.startsWith("/admin")) {
    return NextResponse.next();
  }

  const token = request.cookies.get(AUTH_COOKIE)?.value;
  const role = request.cookies.get(ROLE_COOKIE)?.value as UserRole | undefined;

  if (!token) {
    const loginUrl = new URL("/login", request.url);
    loginUrl.searchParams.set("next", pathname);
    return NextResponse.redirect(loginUrl);
  }

  if (role !== "ADMIN") {
    return NextResponse.redirect(new URL("/forbidden", request.url));
  }

  return NextResponse.next();
}

export const config = {
  matcher: ["/admin/:path*"],
};
