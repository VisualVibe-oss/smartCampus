import type { Metadata } from "next";
import { SmartCampusProvider } from "@/context/SmartCampusContext";
import "@/styles/globals.css";

export const metadata: Metadata = {
  title: {
    default: "SmartCampus · Gestion des salles et réservations",
    template: "%s · SmartCampus",
  },
  description:
    "Interface web SmartCampus pour consulter les salles du campus, suivre ses réservations de 168 heures et administrer les espaces.",
};

export default function RootLayout({ children }: { children: React.ReactNode }) {
  return (
    <html lang="fr">
      <body>
        <SmartCampusProvider>{children}</SmartCampusProvider>
      </body>
    </html>
  );
}
