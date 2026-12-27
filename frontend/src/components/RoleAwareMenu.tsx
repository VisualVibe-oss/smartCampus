"use client";

import Link from "next/link";

export type UserRole = "STUDENT" | "STAFF" | "ADMIN";

type MenuItem = {
  href: string;
  label: string;
  roles: UserRole[];
};

const MENU_ITEMS: MenuItem[] = [
  { href: "/dashboard", label: "Tableau de bord", roles: ["STUDENT", "STAFF", "ADMIN"] },
  { href: "/reservations", label: "Réservations", roles: ["STUDENT", "STAFF", "ADMIN"] },
  { href: "/rooms", label: "Salles", roles: ["STUDENT", "STAFF", "ADMIN"] },
  { href: "/admin", label: "Administration", roles: ["ADMIN"] },
];

export function RoleAwareMenu({ role }: { role: UserRole | null }) {
  const visibleItems = MENU_ITEMS.filter((item) => role && item.roles.includes(role));

  return (
    <nav aria-label="Navigation principale">
      <ul>
        {visibleItems.map((item) => (
          <li key={item.href}>
            <Link href={item.href}>{item.label}</Link>
          </li>
        ))}
      </ul>
    </nav>
  );
}

export function canAccessAdmin(role: UserRole | null): boolean {
  return role === "ADMIN";
}
