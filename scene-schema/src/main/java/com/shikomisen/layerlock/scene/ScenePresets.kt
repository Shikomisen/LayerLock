package com.shikomisen.layerlock.scene

/**
 * Starter scenes.
 *
 * The seeded ones ([all]) use colour/gradient backgrounds rather than media URIs, so a fresh install
 * has something that renders correctly before the user has picked a single photo — and so they keep
 * rendering after a `content://` permission is revoked. [collage] is the exception, built from photos
 * the user has just picked.
 */
object ScenePresets {

    fun blank(sceneId: String, name: String = "Untitled scene"): Scene = Scene(
        sceneId = sceneId,
        name = name,
        target = ScreenTarget.LOCK,
        background = Background(type = BackgroundType.GRADIENT),
        layers = listOf(
            ClockLayer(
                id = "clock",
                z = 20,
                transform = Transform(x = 540f, y = 620f),
                style = TextStyleSpec(fontSize = 190f, weight = 300, shadow = true),
            ),
            DateLayer(
                id = "date",
                z = 30,
                transform = Transform(x = 540f, y = 780f),
                style = TextStyleSpec(fontSize = 46f, weight = 400, shadow = true),
            ),
        ),
    )

    fun midnight(sceneId: String): Scene = Scene(
        sceneId = sceneId,
        name = "Midnight",
        target = ScreenTarget.LOCK,
        background = Background(
            type = BackgroundType.GRADIENT,
            color = "#FF05060B",
            colorEnd = "#FF1B2340",
            gradientAngle = 115f,
        ),
        layers = listOf(
            ClockLayer(
                id = "clock",
                z = 20,
                transform = Transform(x = 540f, y = 700f),
                style = TextStyleSpec(
                    fontFamily = "sans-serif-thin",
                    fontSize = 230f,
                    weight = 200,
                    letterSpacing = -0.02f,
                    shadow = true,
                ),
            ),
            DateLayer(
                id = "date",
                z = 30,
                transform = Transform(x = 540f, y = 880f),
                style = TextStyleSpec(fontSize = 44f, weight = 400, allCaps = true, letterSpacing = 0.18f),
            ),
            WidgetLayer(
                id = "battery",
                z = 40,
                transform = Transform(x = 540f, y = 2120f),
                gridSnapped = true,
                widgetKind = WidgetKind.BATTERY,
                style = TextStyleSpec(fontSize = 34f, weight = 500),
            ),
        ),
    )

    fun stacked(sceneId: String): Scene = Scene(
        sceneId = sceneId,
        name = "Stacked",
        target = ScreenTarget.BOTH,
        background = Background(
            type = BackgroundType.GRADIENT,
            color = "#FF2B1B3D",
            colorEnd = "#FFE0654A",
            gradientAngle = 70f,
            dim = 0.15f,
        ),
        layers = listOf(
            TextLayer(
                id = "headline",
                z = 10,
                transform = Transform(x = 540f, y = 480f, rotation = 352f),
                text = "GOOD\nMORNING",
                style = TextStyleSpec(
                    fontFamily = "sans-serif-black",
                    fontSize = 130f,
                    weight = 900,
                    allCaps = true,
                    lineHeightMultiplier = 0.95f,
                    color = "#33FFFFFF",
                ),
            ),
            ClockLayer(
                id = "clock",
                z = 20,
                transform = Transform(x = 540f, y = 1180f),
                style = TextStyleSpec(fontFamily = "sans-serif-medium", fontSize = 210f, weight = 500),
            ),
            DateLayer(
                id = "date",
                z = 30,
                transform = Transform(x = 540f, y = 1330f),
                style = TextStyleSpec(fontSize = 42f, weight = 400),
                pattern = "EEEE d MMMM",
            ),
        ),
    )

    /**
     * A full-screen collage of [items] behind a clock and date: what "New collage" in the library
     * starts from.
     *
     * The collage fills the canvas and sits at the back, so everything the user adds later lands in
     * front of it. Its slight dim and the text shadows are there because the text sits over photos
     * nobody has seen yet, and a busy one would otherwise swallow a thin white clock. The gradient
     * shows through the gaps between slots (and any empty cells), which a flat colour makes look
     * like missing pixels.
     *
     * Unlike the other presets this one does refer to media, so [items] should already be copies in
     * app storage (see `MediaImporter`), not picker URIs whose grant ends with the picking Activity.
     */
    fun collage(
        sceneId: String,
        items: List<CollageItem>,
        layoutId: String = CollageLayouts.DEFAULT_ID,
    ): Scene {
        val canvas = CanvasSize()
        val window = clearWindowCentre(CollageLayouts.get(layoutId), canvas)
        val textX = window?.first ?: (canvas.width / 2f)
        val textY = window?.second ?: COLLAGE_TOP_TEXT_Y

        return Scene(
            sceneId = sceneId,
            name = "Collage",
            target = ScreenTarget.LOCK,
            canvas = canvas,
            background = Background(
                type = BackgroundType.GRADIENT,
                color = "#FF0F1016",
                colorEnd = "#FF2F2A3D",
                gradientAngle = 160f,
            ),
            layers = listOf(
                CollageLayer(
                    id = "collage",
                    z = 10,
                    transform = Transform(x = canvas.width / 2f, y = canvas.height / 2f),
                    width = canvas.width.toFloat(),
                    height = canvas.height.toFloat(),
                    layout = layoutId,
                    items = items,
                    dim = 0.12f,
                ),
                ClockLayer(
                    id = "clock",
                    z = 20,
                    transform = Transform(x = textX, y = textY - CLOCK_TO_DATE / 2f),
                    style = TextStyleSpec(fontSize = 190f, weight = 300, shadow = true, shadowRadius = 24f),
                ),
                DateLayer(
                    id = "date",
                    z = 30,
                    transform = Transform(x = textX, y = textY + CLOCK_TO_DATE / 2f),
                    style = TextStyleSpec(fontSize = 46f, weight = 400, shadow = true, shadowRadius = 16f),
                ),
            ),
        )
    }

    /**
     * The centre of [layout]'s empty window, in canvas px, when it has one big enough for a clock and
     * date — so on a layout drawn with room for the time, the time goes there and sits over the
     * background rather than over a photo. Null when the layout fills every cell, or leaves a gap too
     * small or too ragged to read as a window.
     */
    private fun clearWindowCentre(layout: CollageLayout, canvas: CanvasSize): Pair<Float, Float>? {
        val filled = layout.slots.flatten().toHashSet()
        val empty = (0 until layout.rows).flatMap { row ->
            (0 until layout.columns).map { column -> CollageLayout.Cell(column, row) }
        }.filterNot { it in filled }
        if (empty.isEmpty()) return null

        val minColumn = empty.minOf { it.column }
        val maxColumn = empty.maxOf { it.column } + 1
        val minRow = empty.minOf { it.row }
        val maxRow = empty.maxOf { it.row } + 1
        // Scattered empty cells are holes in the mosaic, not somewhere text could sit.
        if ((maxColumn - minColumn) * (maxRow - minRow) != empty.size) return null

        val cellWidth = canvas.width.toFloat() / layout.columns
        val cellHeight = canvas.height.toFloat() / layout.rows
        if ((maxColumn - minColumn) * cellWidth < WINDOW_MIN_WIDTH) return null
        if ((maxRow - minRow) * cellHeight < WINDOW_MIN_HEIGHT) return null

        return (minColumn + maxColumn) / 2f * cellWidth to (minRow + maxRow) / 2f * cellHeight
    }

    /** Where a collage's clock and date centre when the layout leaves no window: lock-clock height. */
    private const val COLLAGE_TOP_TEXT_Y = 540f

    /** Distance between the clock's and the date's centres, as in [blank]. */
    private const val CLOCK_TO_DATE = 160f

    /** Room the 190 px clock and the date below it need, with a little margin. */
    private const val WINDOW_MIN_WIDTH = 500f
    private const val WINDOW_MIN_HEIGHT = 360f

    fun all(idFactory: () -> String): List<Scene> = listOf(midnight(idFactory()), stacked(idFactory()))
}
