package com.example.demo.dto;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.util.UUID;

public class RoomPatchRequestValidator implements ConstraintValidator<ValidRoomPatch, RoomPatchRequest> {

    private static final int CODE_MAX_LENGTH = 30;
    private static final int NAME_MAX_LENGTH = 120;
    private static final int BUILDING_MAX_LENGTH = 120;

    @Override
    public boolean isValid(RoomPatchRequest request, ConstraintValidatorContext context) {
        if (request == null) {
            return true;
        }
        boolean valid = true;
        context.disableDefaultConstraintViolation();

        if (!request.hasAnyField()) {
            addViolation(context, "request", "Au moins un champ à modifier doit être fourni.");
            return false;
        }

        if (request.isCodePresent()) {
            valid &= validateTextField(context, "code", request.getCode(), CODE_MAX_LENGTH,
                    "Le code ne peut pas être null ; omettez le champ pour conserver la valeur actuelle.",
                    "Le code est obligatoire.",
                    "Le code ne doit pas dépasser 30 caractères.");
        }

        if (request.isNamePresent()) {
            valid &= validateTextField(context, "name", request.getName(), NAME_MAX_LENGTH,
                    "Le nom ne peut pas être null ; omettez le champ pour conserver la valeur actuelle.",
                    "Le nom est obligatoire.",
                    "Le nom ne doit pas dépasser 120 caractères.");
        }

        if (request.isBuildingPresent()) {
            valid &= validateTextField(context, "building", request.getBuilding(), BUILDING_MAX_LENGTH,
                    "Le bâtiment ne peut pas être null ; omettez le champ pour conserver la valeur actuelle.",
                    "Le bâtiment est obligatoire.",
                    "Le bâtiment ne doit pas dépasser 120 caractères.");
        }

        if (request.isCapacityPresent()) {
            Integer capacity = request.getCapacity();
            if (capacity == null) {
                addViolation(context, "capacity",
                        "La capacité ne peut pas être null ; omettez le champ pour conserver la valeur actuelle.");
                valid = false;
            } else if (capacity <= 0) {
                addViolation(context, "capacity", "La capacité doit être strictement positive.");
                valid = false;
            }
        }

        if (request.isActivePresent() && request.getActive() == null) {
            addViolation(context, "active",
                    "Le champ active ne peut pas être null ; omettez-le pour conserver la valeur actuelle.");
            valid = false;
        }

        if (request.isEquipmentIdsPresent()) {
            if (request.getEquipmentIds() == null) {
                addViolation(context, "equipmentIds",
                        "equipmentIds ne peut pas être null ; utilisez [] pour retirer tous les équipements ou omettez le champ.");
                valid = false;
            } else {
                for (UUID equipmentId : request.getEquipmentIds()) {
                    if (equipmentId == null) {
                        addViolation(context, "equipmentIds", "Un identifiant d'équipement ne peut pas être null.");
                        valid = false;
                        break;
                    }
                }
            }
        }

        return valid;
    }

    private boolean validateTextField(ConstraintValidatorContext context, String field, String value,
            int maxLength, String nullMessage, String blankMessage, String tooLongMessage) {
        if (value == null) {
            addViolation(context, field, nullMessage);
            return false;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            addViolation(context, field, blankMessage);
            return false;
        }
        if (trimmed.length() > maxLength) {
            addViolation(context, field, tooLongMessage);
            return false;
        }
        return true;
    }

    private void addViolation(ConstraintValidatorContext context, String field, String message) {
        context.buildConstraintViolationWithTemplate(message)
                .addPropertyNode(field)
                .addConstraintViolation();
    }
}
