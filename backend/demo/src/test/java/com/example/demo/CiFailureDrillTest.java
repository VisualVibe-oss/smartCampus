package com.example.demo;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Test de scénario d'échec contrôlé pour la validation de la porte qualité CI (SC-28).
 *
 * <p>Exclu par défaut de la suite Surefire standard ({@code excludedGroups=ci-failure-drill})
 * afin de ne pas altérer les comptes Surefire/Failsafe normaux et de ne jamais introduire
 * de test cassé sur {@code main}. Exécuté uniquement via le profil Maven explicite
 * {@code -Pci-failure-drill} avec {@code -Dsmartcampus.ci.injectFailure=true} pour prouver
 * qu'un échec JUnit fait échouer le pipeline Jenkins et bloque toutes les étapes aval.
 */
@Tag("ci-failure-drill")
class CiFailureDrillTest {

    @Test
    void controlledFailureDrillBlocksDownstreamStagesWhenActivated() {
        boolean injectFailure = Boolean.getBoolean("smartcampus.ci.injectFailure");
        assertFalse(
                injectFailure,
                "Echec volontaire controle CI (SC-28) active via -Dsmartcampus.ci.injectFailure=true : "
                        + "les etapes aval (Docker, verification image, Compose, livraison) doivent etre bloquees.");
    }
}
