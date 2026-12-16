# Alimentos y Recetas en Android

Las pestañas **Alimentos** y **Recetas** usan Jetpack Compose. La barra inferior abre el formulario del módulo activo. El selector de **Hoy** puede abrir un alimento nuevo con su búsqueda. **Guardar y registrar** vuelve a Hoy conservando la fecha y la sección de origen.

## Alimentos

- La lista abre el editor al tocar una fila. Busca por nombre y marca en el catálogo local. Si hay conexión, agrega coincidencias remotas y semánticas sin reemplazar las filas locales. El menú de filtros combina la fuente y los avisos pendientes. El catálogo base permite guardar una copia. Los alimentos propios permiten editar, marcar revisado, borrar y deshacer.
- El formulario usa los 108 micronutrientes del contrato compartido. Muestra los ocho principales y los favoritos. Los demás se agrupan por categoría. El cálculo Atwater incluye alcohol, fibra y polialcoholes. Los avisos de composición evalúan el valor por 100 g. La conversión desde ml exige una densidad explícita. Las porciones conservan su peso absoluto.
- **Datos con IA** acepta descripción, EAN y hasta dos fotos desde cámara o selector de archivos. Valida el dígito verificador antes de consultar Open Food Facts. Prioriza la etiqueta transcrita y solo combina cantidades en la misma base. Señala campos desconocidos, diferencias entre fuentes y edulcorantes sin cantidad declarada. Las sugerencias USDA aparecen para alimentos genéricos. La demo usa los ejemplos fijos de iOS.
- **Importar** acepta texto pegado o un archivo CSV. Muestra los errores y avisos y envía únicamente las filas válidas. **Descargar plantilla** guarda un CSV con las columnas del catálogo en la ubicación que se elija en Android.

## Recetas

- El editor abre el snapshot con revisión. Busca ingredientes en el catálogo y permite capturar gramos, onzas o volumen según su densidad. Los cambios de unidad conservan los gramos. Las porciones del alimento se pueden sumar a la cantidad de un ingrediente.
- El pegado acepta cantidades inequívocas. Conserva las líneas sin resolver y permite escoger entre coincidencias. El guardado requiere corregir o quitar esas líneas. El editor muestra el aporte por 100 g, la cobertura parcial de micronutrientes, el peso cocido y el ajuste de ingredientes al total.
- **Datos con IA** revisa recetas duplicadas y descompone un platillo o bebida en ingredientes revisables. Respeta los alias guardados. Un ingrediente de IA se puede reemplazar por un alimento del catálogo o por datos USDA. Los alimentos nuevos se pueden guardar por separado o confirmar en la misma transacción que guarda la receta.
- El guardado usa `save_recipe_checked`. La cola conserva cada UUID de operación y aplica las revisiones de los recibos a las ediciones posteriores de la misma receta. El borrado usa el snapshot correspondiente. **Deshacer** vuelve a encolar la receta con su ID y sus ingredientes originales.

## Cobertura de pruebas

| Caso de iOS | Prueba en Android |
| --- | --- |
| Gesto de borrado con propiedad, toque de edición y filtros combinados | `CatalogFlowsTest.foodFiltersSwipesAndOwnedEdit` |
| EAN inválido y datos fijos en demo | `CatalogFlowsTest.demoFoodLookupRejectsInvalidEanAndPrefillsLabel`, `CatalogParityTest.foodSourcesProtectIdentityBasisAndExplicitZero` |
| Importación de filas válidas y rechazo de cantidades incompletas | `CatalogFlowsTest.csvSendsOnlyValidRows`, `CatalogParityTest.csvPreviewsValidRowsExplicitZerosAndAtypicalValues` |
| Pegado, selección de coincidencias, densidad y cambios de unidad | `CatalogParityTest.recipePasteAndUnitsAreUnambiguous` |
| Vista previa y cobertura de micronutrientes | `CatalogFlowsTest.compactRecipePreviewPreservesPartialAndMissingMicros`, `CatalogParityTest.cookedRecipeCoverageAndAtomicWriteEnvelope` |
| Alta sin recibo, reapertura y reenvío con el mismo UUID | `CatalogQueueTest.missingReceiptReopensWithSameFoodAndOperationIds` |
| Alta, segunda edición, borrado y restauración en cola | `CatalogQueueTest.queuedRecipeEditsAndUndoUseConfirmedServerRevisions` |

Se compararon las capturas de referencia del iPhone SE para las dos listas, la edición de receta con teclado, la vista previa de micronutrientes y el formulario de alimentos con tamaño accesible en inglés. La compilación local con Kotlin 2.1.21 y el compilador de Compose verificó las fuentes de la app y las pruebas instrumentadas. JUnit ejecutó 35 pruebas locales en el checkout integrado. Las pruebas instrumentadas, las capturas nuevas de Android y la cámara física quedan sujetas al resultado de Android CI y a la comprobación en dispositivo.
