# Progreso en Android

En **Progreso**, abre **Dashboard** o **Medidas**. La navegación y el orden de las tarjetas siguen las vistas de iPhone [DashboardView](../macos/Sources/NutriApp/DashboardView.swift) y [BodyView](../macos/Sources/NutriApp/BodyView.swift). Android usa gráficos Compose, selectores del sistema y el mismo esquema de preferencias y medidas.

## Dashboard

Los presets históricos terminan ayer. **Hoy** incluye el día en curso. **Custom** guarda rangos con fecha de fin fija o móvil. **Fases** selecciona la fase más reciente, su anterior o todas las fases de una meta. El análisis usa los días seleccionados y sus objetivos vigentes. En una unión de fases se omite la comparación anterior y se excluyen los días entre las fases elegidas. Una referencia vencida conserva la ingesta observada y omite la comparación de adherencia de ese periodo.

**Análisis estándar** permite sumar, promediar y, con los días necesarios, calcular mediana con rango intercuartílico, desviación estándar con coeficiente de variación, pendiente diaria y adherencia bayesiana con intervalo creíble. Los datos parciales se identifican. El cero declarado conserva su valor. Toca un punto del gráfico o una celda del calendario para leer el dato. En el radar, toca un eje para ver el porcentaje. **Mis gráficas** permite elegir hasta cuatro variables de dos unidades, agrupar y editar, ordenar o borrar con **Deshacer**.

**Exportar** abre el selector de documentos para el CSV de registros, el CSV de resumen o el PDF del periodo. La vista previa rasteriza las páginas del mismo PDF que se guarda. **Preguntar** usa el proxy de IA y la bitácora de hasta 92 días. La demo identifica su respuesta de ejemplo.

## Medidas

Toca la fecha para abrir el calendario. El **+** sitúa el cursor en **Peso**. Cada cambio actualiza el borrador de esa cuenta y fecha. Al salir del campo, cambiar de fecha o terminar de escribir, el cliente valida y prepara su sincronización. Un día todavía sin descargar usa `offline_body_capture`, que conserva las medidas y notas ya presentes y detecta colisiones. Una edición sobre una fila conocida usa valores esperados y la cola de cambios. Si el servidor rechaza una edición por concurrencia, abre **Revisar cambios**. La app guarda el intento y su mensaje. Quitar el último dato de un día sin fotos ofrece **Deshacer**.

En **Más medidas**, marca una medida como favorita para promoverla al primer bloque. Consulta masa libre de grasa, IMC y FFMI sin normalizar y sus fórmulas. Ingresa la altura en Perfil para calcular IMC y FFMI. Las medidas guardadas aparecen en **Tendencia**.

En **Importar**, abre o pega un CSV. Revisa exclusiones, advertencias y fechas existentes. **Complementar** conserva los campos omitidos. **Reemplazar** usa las medidas y nota del CSV para esa fecha. Ambos modos conservan las fotos. Android encola y comprueba cada día de forma independiente. Una interrupción puede dejar parte del lote pendiente.

En **Añadir fotos**, elige cámara, biblioteca o Archivos. Android usa sus selectores nativos y puede preparar varias fotos. Se muestran subidas y borrados pendientes. La cola conserva la ruta y la imagen mientras verifica el objeto y su referencia. Un reintento confirma el objeto antes de enlazarlo o confirma que fue retirado antes de quitar su referencia. La eliminación de una foto requiere confirmación. Nutri reanuda las fotos al reabrir con la misma cuenta o reconectar mientras está abierta.

## Evidencia y pruebas

Los ID corresponden a la [batería predeterminada](../docs/REVISION-INTEGRAL.md#progreso--dashboard). Los controles instrumentados usan una cuenta y datos sintéticos. La aprobación en teléfono requiere ejecutar la [prueba física de Android](README.md#prueba-física).

| Caso | Prueba Android | Verificación pendiente en dispositivo |
| --- | --- | --- |
| D-01 | `ProgressDataTest.phaseUnionKeepsCalendarOffsetsAndDisablesPreviousComparison` y selección de **Hoy** en `ProgressScreensTest`. | Guardar, editar, borrar, deshacer y releer un rango en otra sesión. |
| D-02 | `ProgressDataTest` comprueba unión, fechas, suma, mediana, tendencia, cobertura y el intervalo beta simétrico. | Comparar todas las operaciones y los avisos con el fixture integral de iPhone. |
| D-03 | `ProgressScreensTest` comprueba que la gráfica reabre con proteína elegida y que el radar muestra el porcentaje. `ProgressDataTest` comprueba la agregación de una medida y el hueco de un micro parcial. | Comparar visualmente las cuatro series, los dos ejes y el radar en pantalla compacta y orientación horizontal. |
| D-04 | `ProgressDataTest` comprueba que CSV conserva comillas, cobertura y celdas ausentes. | Guardar y reabrir ambos CSV y PDF, cancelar, y probar que un informe largo pagina y un error de proveedor avisa. |
| D-05 | `ProgressDataTest` comprueba formato de contexto, cobertura, nutrientes deduplicados, 92 días y límite de 400 alimentos. | Cuenta autorizada, consulta sobre un dato conocido y comprobación de referencias contra Dashboard. |
| M-01, M-02 | `ProgressDataTest` comprueba CAS, rechazo de número inválido y reconocimiento de la edición enviada sin perder la siguiente. `ProgressScreensTest` comprueba navegación por fecha. | Cambiar de fecha con el peso editado, forzar cierre, reconectar y verificar el borrador y el dato confirmado en otro cliente. Incluir fecha no descargada y una colisión. |
| M-03 | Cálculo de derivados en `ProgressDataTest` y presentación en `ProgressScreensTest`. | Favoritos, sueño e inputs segmentales con texto ampliado y TalkBack. |
| M-04 | `ProgressDataTest` cubre aliases, duplicados de fecha y de columnas y advertencias. | Complementar y reemplazar una fecha con fotos y otra ya modificada en otro cliente. |
| M-05, M-06 | `ProgressDataTest` comprueba que la referencia de fotos requiere la lista esperada y que borrar la última foto comprueba nota y métricas. | Selectores, permisos, cancelación, imagen ilegible, corte real de red entre Storage y metadatos, subida múltiple parcial, relanzamiento y cambio de cuenta. |

`ProgressScreensTest` genera `progress-dashboard.png` y `progress-body.png` cuando la automatización suministra `additionalTestOutputDir`. Las capturas de referencia de iPhone corresponden a **06 Dashboard** y **07 Medidas del día** en `testLocalDemoNavigationAndWaterSettings`. La apariencia en Android depende del tamaño de ventana, la escala de texto y los selectores instalados.
