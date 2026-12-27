import type { LoginRequest, RoomPatchRequest, RoomResponse } from "@/types/contracts";

export interface LoginValidationErrors {
  email?: string;
  password?: string;
}

const EMAIL_PATTERN = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function validateLoginForm(input: LoginRequest): LoginValidationErrors {
  const errors: LoginValidationErrors = {};
  const trimmedEmail = input.email.trim();

  if (!trimmedEmail) {
    errors.email = "L'adresse e-mail est obligatoire.";
  } else if (trimmedEmail.length > 255) {
    errors.email = "L'adresse e-mail ne doit pas dépasser 255 caractères.";
  } else if (!EMAIL_PATTERN.test(trimmedEmail)) {
    errors.email = "Saisis une adresse e-mail valide (ex. prenom.nom@universite.ma).";
  }

  if (!input.password.trim()) {
    errors.password = "Le mot de passe est obligatoire.";
  } else if (new TextEncoder().encode(input.password).length > 72) {
    errors.password = "Le mot de passe ne doit pas dépasser 72 caractères.";
  }

  return errors;
}

export interface RoomEditValidationErrors {
  code?: string;
  name?: string;
  building?: string;
  capacity?: string;
}

export function validateRoomEdit(
  patch: Pick<RoomPatchRequest, "code" | "name" | "building" | "capacity">,
  existingRooms: RoomResponse[],
  currentRoomId: string
): RoomEditValidationErrors {
  const errors: RoomEditValidationErrors = {};
  const code = (patch.code ?? "").trim();
  const name = (patch.name ?? "").trim();
  const building = (patch.building ?? "").trim();

  if (!code) {
    errors.code = "Le code de la salle est obligatoire.";
  } else if (code.length > 30) {
    errors.code = "Le code ne doit pas dépasser 30 caractères.";
  }

  if (!name) {
    errors.name = "Le nom de la salle est obligatoire.";
  } else if (name.length > 120) {
    errors.name = "Le nom ne doit pas dépasser 120 caractères.";
  }

  if (!building) {
    errors.building = "Le bâtiment est obligatoire.";
  } else if (building.length > 120) {
    errors.building = "Le bâtiment ne doit pas dépasser 120 caractères.";
  }

  if (patch.capacity === undefined || !Number.isInteger(patch.capacity) || patch.capacity <= 0) {
    errors.capacity = "La capacité doit être un entier strictement positif.";
  }

  if (!errors.code && !errors.building) {
    const duplicate = existingRooms.some(
      (room) =>
        room.id !== currentRoomId &&
        room.building.trim().toLowerCase() === building.toLowerCase() &&
        room.code.trim().toLowerCase() === code.toLowerCase()
    );
    if (duplicate) {
      errors.code = "Une salle utilise déjà ce code dans ce bâtiment.";
    }
  }

  return errors;
}
