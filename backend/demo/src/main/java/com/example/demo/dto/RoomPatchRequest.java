package com.example.demo.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;
import java.util.Set;
import java.util.UUID;

/**
 * DTO de modification partielle d'une salle ({@code PATCH /api/admin/rooms/{id}}, SC-41).
 *
 * <p>Chaque champ dispose d'un indicateur de présence renseigné par Jackson lors de la
 * désérialisation :
 * <ul>
 *   <li>Propriété <strong>absente</strong> du JSON : la valeur actuelle en base est conservée.</li>
 *   <li>Propriété <strong>explicitement {@code null}</strong> : rejetée en HTTP 400 car aucun champ
 *       d'une salle n'est nullable en base (utiliser {@code "equipmentIds": []} pour vider les
 *       équipements).</li>
 *   <li>Propriété <strong>inconnue</strong> (ex. {@code id}, {@code is_active}) : rejetée en HTTP
 *       400 via {@code spring.jackson.deserialization.fail-on-unknown-properties=true}.</li>
 * </ul>
 *
 * <p>Le champ JSON {@code active} suit les conventions existantes ({@link RoomRequest},
 * {@link RoomResponse}) et correspond à la colonne SQL {@code rooms.is_active}.
 */
@ValidRoomPatch
public class RoomPatchRequest {

    private boolean codePresent;
    private String code;

    private boolean namePresent;
    private String name;

    private boolean buildingPresent;
    private String building;

    private boolean capacityPresent;
    private Integer capacity;

    private boolean activePresent;
    private Boolean active;

    private boolean equipmentIdsPresent;
    private Set<UUID> equipmentIds;

    public RoomPatchRequest() {
    }

    @JsonSetter("code")
    public void setCode(String code) {
        this.codePresent = true;
        this.code = code;
    }

    @JsonSetter("name")
    public void setName(String name) {
        this.namePresent = true;
        this.name = name;
    }

    @JsonSetter("building")
    public void setBuilding(String building) {
        this.buildingPresent = true;
        this.building = building;
    }

    @JsonSetter("capacity")
    public void setCapacity(Integer capacity) {
        this.capacityPresent = true;
        this.capacity = capacity;
    }

    @JsonSetter("active")
    public void setActive(Boolean active) {
        this.activePresent = true;
        this.active = active;
    }

    @JsonSetter("equipmentIds")
    public void setEquipmentIds(Set<UUID> equipmentIds) {
        this.equipmentIdsPresent = true;
        this.equipmentIds = equipmentIds;
    }

    @JsonIgnore
    public boolean isCodePresent() {
        return codePresent;
    }

    public String getCode() {
        return code;
    }

    @JsonIgnore
    public boolean isNamePresent() {
        return namePresent;
    }

    public String getName() {
        return name;
    }

    @JsonIgnore
    public boolean isBuildingPresent() {
        return buildingPresent;
    }

    public String getBuilding() {
        return building;
    }

    @JsonIgnore
    public boolean isCapacityPresent() {
        return capacityPresent;
    }

    public Integer getCapacity() {
        return capacity;
    }

    @JsonIgnore
    public boolean isActivePresent() {
        return activePresent;
    }

    public Boolean getActive() {
        return active;
    }

    @JsonIgnore
    public boolean isEquipmentIdsPresent() {
        return equipmentIdsPresent;
    }

    public Set<UUID> getEquipmentIds() {
        return equipmentIds;
    }

    @JsonIgnore
    public boolean hasAnyField() {
        return codePresent || namePresent || buildingPresent
                || capacityPresent || activePresent || equipmentIdsPresent;
    }
}
