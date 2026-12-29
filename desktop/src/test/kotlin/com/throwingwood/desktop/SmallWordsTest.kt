package com.throwingwood.desktop

import com.throwingwood.app.*
import com.throwingwood.pitch.KubbMode
import java.nio.file.Files
import kotlin.test.*

/** Two small answers other screens lean on. */
class SmallWordsTest {
    @Test fun theVersionIsOneNumberWhenTheEnginesIsTheSame() {
        assertEquals("4.3.4",versionLabel("4.3.4","4.3.4"))
        assertEquals("4.3.5 (4.3.4)",versionLabel("4.3.4","4.3.5"))
    }
    @Test fun kubbKeepsItsSceneAndAModeHasItsOwn() {
        val dir=Files.createTempDirectory("tw-scene-for").toFile()
        try {
            Game(dir).use {g->
                assertEquals(g.backyard.scene,g.sceneFor(KubbMode.KUBB))
                g.pitchOptions=mapOf("scene" to "neon")
                assertEquals("neon",g.sceneFor(KubbMode.KUBB))
                for(mode in KubbMode.entries-KubbMode.KUBB)assertNull(g.sceneFor(mode),mode.name)
            }
        } finally {dir.deleteRecursively()}
    }
}
