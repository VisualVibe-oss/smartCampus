import { addReservationDuration, computeDisplayStatus } from "@/lib/format";
import type {
  AdminReservationResponse,
  EquipmentSummary,
  ReservationStatus,
  RoomCatalogueResponse,
  RoomResponse,
  UserResponse,
} from "@/types/contracts";

export type DemoProfileKey = "student" | "staff" | "admin";

export interface DemoDataset {
  users: Record<DemoProfileKey, UserResponse>;
  extraHolders: UserResponse[];
  equipments: EquipmentSummary[];
  rooms: RoomResponse[];
  reservations: AdminReservationResponse[];
}

const HOUR_MS = 60 * 60 * 1000;
const DAY_MS = 24 * HOUR_MS;

function offsetIso(base: Date, deltaMs: number): string {
  return new Date(base.getTime() + deltaMs).toISOString();
}

function sortEquipments(items: EquipmentSummary[]): EquipmentSummary[] {
  return [...items].sort((a, b) =>
    a.name.localeCompare(b.name, "fr", { sensitivity: "base" }) ||
    a.name.localeCompare(b.name) ||
    a.id.localeCompare(b.id)
  );
}

/**
 * Construit un jeu de données de démonstration en mémoire, aligné sur
 * DemoReferenceDataInitializer.java et ReservationService.java.
 * Toutes les dates sont relatives à l'horloge fournie (horloge fixe en tests).
 * Aucun compte réel ni nom des maquettes n'est utilisé.
 */
export function createDemoDataset(referenceNow: Date): DemoDataset {
  const anchor = new Date(referenceNow.getTime());
  anchor.setUTCMinutes(0, 0, 0);

  const equipments: EquipmentSummary[] = sortEquipments([
    { id: "eq-01", name: "Climatisation" },
    { id: "eq-02", name: "Écran interactif" },
    { id: "eq-03", name: "HDMI" },
    { id: "eq-04", name: "Microphone" },
    { id: "eq-05", name: "Ordinateurs" },
    { id: "eq-06", name: "Projecteur" },
    { id: "eq-07", name: "Système audio" },
    { id: "eq-08", name: "Tableau blanc" },
    { id: "eq-09", name: "Visioconférence" },
  ]);

  const eqByName = new Map(equipments.map((item) => [item.name, item]));
  const pickEquipments = (names: string[]): { ids: string[]; items: EquipmentSummary[] } => {
    const items = sortEquipments(
      names
        .map((name) => eqByName.get(name))
        .filter((item): item is EquipmentSummary => Boolean(item))
    );
    return { ids: items.map((item) => item.id), items };
  };

  const makeRoom = (
    id: string,
    building: string,
    code: string,
    name: string,
    capacity: number,
    active: boolean,
    equipmentNames: string[]
  ): RoomResponse => {
    const { ids, items } = pickEquipments(equipmentNames);
    return {
      id,
      code,
      name,
      building,
      capacity,
      active,
      equipmentIds: ids,
      equipments: items,
    };
  };

  const rooms: RoomResponse[] = [
    makeRoom("rm-adm-101", "Administration", "ADM-101", "Salle de réunion Direction", 12, true, [
      "Climatisation",
      "Écran interactif",
      "HDMI",
      "Visioconférence",
    ]),
    makeRoom("rm-adm-102", "Administration", "ADM-102", "Salle de réunion Conseil", 20, true, [
      "Climatisation",
      "Microphone",
      "Projecteur",
      "Système audio",
      "Visioconférence",
    ]),
    makeRoom("rm-adm-201", "Administration", "ADM-201", "Salle de réunion Archives", 10, false, [
      "Tableau blanc",
    ]),
    makeRoom(
      "rm-info-101",
      "Informatique",
      "INFO-101",
      "Laboratoire Systèmes Embarqués et Réseaux Distribués",
      24,
      true,
      ["Climatisation", "HDMI", "Ordinateurs", "Projecteur", "Tableau blanc"]
    ),
    makeRoom("rm-info-102", "Informatique", "INFO-102", "Laboratoire Génie Logiciel", 30, true, [
      "Climatisation",
      "Écran interactif",
      "HDMI",
      "Ordinateurs",
      "Tableau blanc",
    ]),
    makeRoom(
      "rm-info-201",
      "Informatique",
      "INFO-201",
      "Laboratoire Sécurité (Maintenance)",
      18,
      false,
      ["HDMI", "Ordinateurs", "Tableau blanc"]
    ),
    makeRoom("rm-let-101", "Lettres", "LET-101", "Salle de cours Voltaire", 35, true, [
      "Projecteur",
      "Tableau blanc",
    ]),
    makeRoom("rm-let-102", "Lettres", "LET-102", "Salle de cours Séminaire", 28, true, [
      "HDMI",
      "Projecteur",
      "Tableau blanc",
      "Visioconférence",
    ]),
    makeRoom("rm-let-201", "Lettres", "LET-201", "Amphithéâtre Humanités", 120, true, [
      "Climatisation",
      "HDMI",
      "Microphone",
      "Projecteur",
      "Système audio",
    ]),
    makeRoom("rm-sci-101", "Sciences", "SCI-101", "Salle de cours Lavoisier", 40, true, [
      "HDMI",
      "Projecteur",
      "Tableau blanc",
    ]),
    makeRoom("rm-sci-102", "Sciences", "SCI-102", "Salle de cours Curie", 32, true, [
      "Climatisation",
      "Écran interactif",
      "Tableau blanc",
    ]),
    makeRoom("rm-sci-301", "Sciences", "SCI-301", "Amphithéâtre Poincaré", 180, true, [
      "Climatisation",
      "HDMI",
      "Microphone",
      "Projecteur",
      "Système audio",
      "Visioconférence",
    ]),
  ];

  const users: Record<DemoProfileKey, UserResponse> = {
    student: {
      id: "usr-demo-student",
      email: "etudiant.demo@smartcampus.test",
      fullName: "Nadia Mansouri",
      role: "STUDENT",
      active: true,
      createdAt: offsetIso(anchor, -120 * DAY_MS),
    },
    staff: {
      id: "usr-demo-staff",
      email: "personnel.demo@smartcampus.test",
      fullName: "Karim El Fassi",
      role: "STAFF",
      active: true,
      createdAt: offsetIso(anchor, -240 * DAY_MS),
    },
    admin: {
      id: "usr-demo-admin",
      email: "admin.demo@smartcampus.test",
      fullName: "Hajar Berrada",
      role: "ADMIN",
      active: true,
      createdAt: offsetIso(anchor, -365 * DAY_MS),
    },
  };

  const extraHolders: UserResponse[] = [
    {
      id: "usr-demo-extra-1",
      email: "abdelrahman.benabdellah-chraibi@smartcampus.test",
      fullName: "Abdelrahman Benabdellah-Chraibi",
      role: "STAFF",
      active: true,
      createdAt: offsetIso(anchor, -180 * DAY_MS),
    },
    {
      id: "usr-demo-extra-2",
      email: "sami.benjelloun@smartcampus.test",
      fullName: "Sami Benjelloun",
      role: "STUDENT",
      active: true,
      createdAt: offsetIso(anchor, -90 * DAY_MS),
    },
  ];

  const roomById = new Map(rooms.map((room) => [room.id, room]));
  const makeReservation = (params: {
    id: string;
    roomId: string;
    user: UserResponse;
    startDeltaMs: number;
    status: ReservationStatus;
    createdDeltaMs: number;
    cancelledDeltaMs?: number;
    revokedDeltaMs?: number;
    revokedBy?: string | null;
    revocationReason?: string | null;
  }): AdminReservationResponse => {
    const room = roomById.get(params.roomId);
    if (!room) {
      throw new Error(`Salle de démo introuvable : ${params.roomId}`);
    }
    const startAt = offsetIso(anchor, params.startDeltaMs);
    const endAt = addReservationDuration(startAt);
    const displayStatus = computeDisplayStatus(params.status, endAt, referenceNow);

    return {
      id: params.id,
      roomId: room.id,
      roomCode: room.code,
      roomName: room.name,
      roomBuilding: room.building,
      userId: params.user.id,
      userFullName: params.user.fullName,
      userEmail: params.user.email,
      startAt,
      endAt,
      status: params.status,
      displayStatus,
      createdAt: offsetIso(anchor, params.createdDeltaMs),
      cancelledAt:
        params.cancelledDeltaMs !== undefined
          ? offsetIso(anchor, params.cancelledDeltaMs)
          : null,
      revokedAt:
        params.revokedDeltaMs !== undefined
          ? offsetIso(anchor, params.revokedDeltaMs)
          : null,
      revokedBy: params.revokedBy ?? null,
      revocationReason: params.revocationReason ?? null,
    };
  };

  const reservations: AdminReservationResponse[] = [
    // Réservations de l'étudiante démo (Nadia Mansouri)
    makeReservation({
      id: "res-demo-01",
      roomId: "rm-info-101",
      user: users.student,
      startDeltaMs: 1 * DAY_MS + 1 * HOUR_MS, // demain à 09:00 UTC si anchor = 08:00 UTC
      status: "CONFIRMED",
      createdDeltaMs: -2 * DAY_MS,
    }),
    makeReservation({
      id: "res-demo-02",
      roomId: "rm-sci-101",
      user: users.student,
      startDeltaMs: -21 * DAY_MS,
      status: "CONFIRMED", // endAt = -14j -> displayStatus = COMPLETED
      createdDeltaMs: -24 * DAY_MS,
    }),
    makeReservation({
      id: "res-demo-03",
      roomId: "rm-let-101",
      user: users.student,
      startDeltaMs: -32 * DAY_MS,
      status: "CANCELLED",
      createdDeltaMs: -35 * DAY_MS,
      cancelledDeltaMs: -33 * DAY_MS,
    }),

    // Réservations du personnel démo (Karim El Fassi) — strictement isolées
    makeReservation({
      id: "res-demo-04",
      roomId: "rm-adm-102",
      user: users.staff,
      startDeltaMs: 2 * DAY_MS + 2 * HOUR_MS,
      status: "CONFIRMED",
      createdDeltaMs: -3 * DAY_MS,
    }),
    makeReservation({
      id: "res-demo-05",
      roomId: "rm-let-201",
      user: users.staff,
      startDeltaMs: -16 * DAY_MS,
      status: "CONFIRMED", // COMPLETED
      createdDeltaMs: -20 * DAY_MS,
    }),

    // Réservation de l'administratrice démo (Hajar Berrada)
    makeReservation({
      id: "res-demo-06",
      roomId: "rm-adm-101",
      user: users.admin,
      startDeltaMs: 4 * DAY_MS + 3 * HOUR_MS,
      status: "CONFIRMED",
      createdDeltaMs: -1 * DAY_MS,
    }),

    // Réservations supplémentaires visibles dans le tableau d'administration
    makeReservation({
      id: "res-demo-07",
      roomId: "rm-sci-301",
      user: extraHolders[0]!,
      startDeltaMs: 3 * DAY_MS + 1 * HOUR_MS,
      status: "CONFIRMED",
      createdDeltaMs: -4 * DAY_MS,
    }),
    makeReservation({
      id: "res-demo-08",
      roomId: "rm-info-102",
      user: extraHolders[1]!,
      startDeltaMs: 5 * DAY_MS + 2 * HOUR_MS,
      status: "REVOKED",
      createdDeltaMs: -6 * DAY_MS,
      revokedDeltaMs: -1 * DAY_MS,
      revokedBy: users.admin.id,
      revocationReason: "Réaffectation exceptionnelle pour maintenance réseau.",
    }),
    makeReservation({
      id: "res-demo-09",
      roomId: "rm-let-102",
      user: extraHolders[1]!,
      startDeltaMs: 6 * DAY_MS + 6 * HOUR_MS,
      status: "CANCELLED",
      createdDeltaMs: -5 * DAY_MS,
      cancelledDeltaMs: -2 * DAY_MS,
    }),
  ].sort((a, b) => Date.parse(b.startAt) - Date.parse(a.startAt));

  return {
    users,
    extraHolders,
    equipments,
    rooms,
    reservations,
  };
}

export function toPublicCatalogueRoom(room: RoomResponse): RoomCatalogueResponse {
  return {
    id: room.id,
    code: room.code,
    name: room.name,
    building: room.building,
    capacity: room.capacity,
    equipment: room.equipments,
  };
}

export function resolveDemoProfileByEmail(
  email: string,
  users: Record<DemoProfileKey, UserResponse>
): DemoProfileKey | null {
  const normalized = email.trim().toLowerCase();
  const entries = Object.entries(users) as [DemoProfileKey, UserResponse][];
  for (const [key, user] of entries) {
    if (user.email.toLowerCase() === normalized) {
      return key;
    }
  }
  return null;
}
