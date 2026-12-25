package com.example.demo.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.demo.dto.EquipmentSummary;
import com.example.demo.entity.Equipment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RoomEquipmentOrderingTests {

    private static final UUID HDMI_UPPER_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID HDMI_LOWER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static Equipment equipment(String name, UUID id) {
        Equipment item = new Equipment();
        item.setId(id);
        item.setName(name);
        return item;
    }

    private static List<String> names(List<EquipmentSummary> summaries) {
        return summaries.stream().map(EquipmentSummary::name).toList();
    }

    private static Set<Equipment> ordered(Equipment... items) {
        Set<Equipment> set = new LinkedHashSet<>();
        Collections.addAll(set, items);
        return set;
    }

    @Test
    void hdmiAndLowercaseHdmiAreOrderedIdenticallyRegardlessOfInputOrder() {
        Equipment upper = equipment("HDMI", HDMI_UPPER_ID);
        Equipment lower = equipment("hdmi", HDMI_LOWER_ID);
        Equipment audio = equipment("Audio", UUID.randomUUID());
        Equipment micro = equipment("Micro", UUID.randomUUID());
        Equipment zoom = equipment("Zoom", UUID.randomUUID());

        List<String> upperFirst = names(RoomService.sortedEquipmentSummaries(
                ordered(zoom, upper, lower, micro, audio)));
        List<String> lowerFirst = names(RoomService.sortedEquipmentSummaries(
                ordered(zoom, lower, upper, micro, audio)));

        assertThat(upperFirst).containsExactly("Audio", "HDMI", "hdmi", "Micro", "Zoom");
        assertThat(lowerFirst).isEqualTo(upperFirst);
    }

    @Test
    void identicalNamesAreFinallyOrderedByUuid() {
        Equipment high = equipment("Projecteur", HDMI_UPPER_ID);
        Equipment low = equipment("Projecteur", HDMI_LOWER_ID);

        List<UUID> forward = RoomService.sortedEquipmentSummaries(ordered(high, low))
                .stream().map(EquipmentSummary::id).toList();
        List<UUID> backward = RoomService.sortedEquipmentSummaries(ordered(low, high))
                .stream().map(EquipmentSummary::id).toList();

        assertThat(forward).containsExactly(HDMI_LOWER_ID, HDMI_UPPER_ID);
        assertThat(backward).isEqualTo(forward);
    }

    @Test
    void everyPermutationProducesTheSameOrder() {
        List<Equipment> items = new ArrayList<>(List.of(
                equipment("HDMI", HDMI_UPPER_ID), equipment("hdmi", HDMI_LOWER_ID),
                equipment("Audio", UUID.randomUUID()), equipment("Micro", UUID.randomUUID()),
                equipment("Zoom", UUID.randomUUID())));
        List<String> expected = List.of("Audio", "HDMI", "hdmi", "Micro", "Zoom");

        for (int shift = 0; shift < items.size(); shift++) {
            Collections.rotate(items, 1);
            assertThat(names(RoomService.sortedEquipmentSummaries(new LinkedHashSet<>(items))))
                    .isEqualTo(expected);
            List<Equipment> reversed = new ArrayList<>(items);
            Collections.reverse(reversed);
            assertThat(names(RoomService.sortedEquipmentSummaries(new LinkedHashSet<>(reversed))))
                    .isEqualTo(expected);
        }
    }
}
