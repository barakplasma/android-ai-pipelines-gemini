package io.github.barakplasma.aipipelines

/** Parse model output through the same format as Import, with extra checks for generated drafts. */
internal object PipelineDraft {
    fun read(response: String): Pipeline {
        val json = response.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val draft = requireNotNull(Backup.read(json).pipelines.singleOrNull()) { "The model must return exactly one pipeline." }
        require(draft.name.isNotBlank()) { "The model returned a pipeline with no name." }
        val pipeline = draft.copy(steps = draft.steps.map { it.copy(baseUrl = "", apiKey = "") })
        val active = pipeline.steps.filter { it.enabled }
        val first = active.firstOrNull()?.kind
        val problem = if (pipeline.scanDocument) documentScannerProblem(active) else inputProblem(
            active, hasImage = first?.image == true, text = "example", hasAudio = first == Kind.TRANSCRIBE,
        )
        require(problem == null) { problem.orEmpty() }
        return pipeline
    }
}
