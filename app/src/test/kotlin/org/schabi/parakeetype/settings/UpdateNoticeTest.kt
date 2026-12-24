package org.schabi.parakeetype.settings

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.schabi.parakeetype.settings.model.ModelId

class UpdateNoticeTest {

    private fun notify(
        isUpdate: Boolean = true,
        selected: ModelId = ModelId.PARAKEET_ULTRA,
        cohereAvailable: Boolean = true,
        alreadyShown: Boolean = false,
    ) = UpdateNotice.shouldNotify(isUpdate, selected, cohereAvailable, alreadyShown)

    @Test fun `updated Parakeet user gets the notice`() { assertThat(notify()).isTrue() }
    @Test fun `Lithuanian user gets the notice`() { assertThat(notify(selected = ModelId.PARAKEET_LITHUANIAN)).isTrue() }
    @Test fun `fresh install gets no notice`() { assertThat(notify(isUpdate = false)).isFalse() }
    @Test fun `Cohere user gets no notice`() { assertThat(notify(selected = ModelId.COHERE_NANO)).isFalse() }
    @Test fun `device without Cohere gets no notice`() { assertThat(notify(cohereAvailable = false)).isFalse() }
    @Test fun `notice shows only once`() { assertThat(notify(alreadyShown = true)).isFalse() }
}
