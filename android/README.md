# Nutri para Android · beta nativa

Cliente en Kotlin y Jetpack Compose para Android 8.0 o posterior (API 26). Identificador `app.nutrimetry.android`. Usa las mismas cuentas que la web. El teléfono recibe un APK firmado que puede actualizarse sin borrar la sesión. No requiere Codex, Android Studio ni una cuenta de Google Play para instalarlo por USB.

## Retomar con Claude Code cuando esté disponible el teléfono

Desde la raíz del checkout habitual de Nutri, pide a Claude Code que siga esta guía. No hace falta trasladar la sesión original. El instalador necesita Bash, GitHub CLI con acceso de lectura al repositorio y Android Platform Tools (`adb`). La comprobación sin teléfono solo necesita Bash, `gh` y `shasum`. En macOS, si falta adb, basta el paquete `android-platform-tools` de Homebrew. No hace falta el SDK completo.

1. Comprueba la rama y el estado del checkout sin sobrescribir trabajo local. Verifica `gh auth status`. Ejecuta `bash android/install.sh --check`. Identifica la ejecución de [Android en GitHub Actions](https://github.com/vryahn/nutri/actions/workflows/android.yml) y su commit. Si el artefacto caducó, ejecuta `gh workflow run android.yml --ref main` con permiso de ejecución y espera a que termine en verde. Para instalar exactamente la misma compilación usa `--run-id ID`.
2. Con el permiso del propietario, conecta el teléfono desbloqueado con un cable de datos, activa Depuración USB y acepta la autorización de esta Mac en el teléfono. Comprueba `adb devices`. Si hay varios, confirma cuál es el correcto y usa `--serial SERIAL`. No guardes el número de serie en el repo ni en el informe.
3. Ejecuta `bash android/install.sh`. Descarga el artefacto de una ejecución correcta en main, comprueba SHA-256 y, si hay apksigner, la firma. CI exige la firma en todos los casos. Se usa `adb install -r`, se abre MainActivity y se comprueba el proceso. Ante firma incompatible, downgrade, bloqueo de instalación o datos pendientes, detente y conserva el estado. Nunca desinstales, limpies datos ni sustituyas la clave para resolver un error.
4. Ejecuta las pruebas físicas siguientes. Registra fecha, modelo y versión de Android, número de ejecución, commit, resultado de cada caso y límites. Mantén fuera del repo credenciales, identificadores, imágenes y datos personales. Al terminar, revoca la depuración USB si solo se habilitó para esta sesión.

### Prueba física

- **Instalación y arranque.** Confirma versión instalada, orientación, legibilidad del teclado y temas claro y oscuro. Reabre la app. Una instalación correcta por sí sola no confirma la interfaz.
- **Cuenta.** Deja que el propietario escriba sus datos. Verifica que el catálogo y una fecha conocida coincidan con la web para la misma cuenta. Nunca uses una contraseña en argumentos de consola.
- **Registro.** Usa una cuenta de prueba o datos expresamente autorizados. Con un alimento de 200 kcal por 100 g, 150 g deben dar 300 kcal y 75 g deben dar 150 kcal. Comprueba el cambio de sección, el borrado y Deshacer. Verifica en web que quede una sola entrada. Revisa una receta, agua y un micro sin dato frente a un cero declarado.
- **Sin conexión.** Tras cargar el catálogo, activa modo avión con permiso. Registra una entrada, cierra y abre Nutri, revisa el pendiente y reconecta. Verifica en web cantidad e identidad sin duplicados. Si persiste un pendiente, conserva la cola y revisa el recibo antes de reintentar. No borres datos ni cierres sesión para forzar la sincronización.
- **Otros módulos.** Revisa una excepción de Objetivos y el historial del mismo día. Prueba altas manuales y medidas solo con autorización para esos datos. Evita modificar los objetivos del plan. No marques casos sin ejecutar como aprobados.

## Recorrido de la versión 1.1

La barra inferior conserva los cinco destinos del iPhone. El botón **+** cambia según la pantalla. El menú del avatar reúne perfil, contraseña, idioma, unidades, tema, configuración, asistente de metas, estado de sincronización y cierre de sesión. La demo utiliza datos temporales y las funciones de IA con cuenta requieren acceso autorizado.

| Destino | Operaciones y verificaciones |
| --- | --- |
| [Hoy](JOURNAL.md) | Fecha local, agua, objetivos y límites, cobertura, diferencia en vivo, búsqueda, recientes y frecuentes. Probar captura, edición, deshacer, arrastre, etiquetas, plantillas, copiar, pegar, CSV y borrado del día. |
| [Alimentos](CATALOG.md) | Alternar filtros, revisar alertas y porciones, densidad y base en g o ml, favoritos, datos por texto o foto, código de barras, fuentes y CSV. Comparar la etiqueta con el resultado antes de guardar. |
| [Recetas](CATALOG.md) | Buscar, pegar o preparar ingredientes con IA. Verificar unidades, peso cocido, aportes por 100 g y cobertura de micros antes de guardar, editar y deshacer. |
| Objetivos | Fases, semana agrupada, separar días, fecha final, excepciones, reglas y asistente. Para las pruebas de escritura usar exclusivamente la demo o una cuenta de pruebas autorizada. |
| [Progreso](PROGRESS.md) | En Dashboard, revisar periodos, fases, estadísticas, radar, gráficas, consulta de la bitácora y exportación CSV y PDF. En Medidas, probar fecha, favoritos, derivados, notas, importación, borradores, fotos y recuperación. |

### Objetivos

**Nueva fase** permite copiar la semana vigente. Los días con los mismos valores se editan juntos. Selecciona uno y toca **Separar un día** para cambiarlo de manera independiente. Una versión desde hoy conserva el historial anterior. En una fase pasada solo se puede cambiar la meta. Una fecha específica con valores tiene prioridad sobre la semana. Al vencer una referencia se conserva la ingesta sin proyectar un objetivo caducado.

El asistente reúne inicio, configuración, tipos de día, macros, electrolitos, techos, reglas, excepciones y resumen. El resumen identifica los reemplazos que requieren confirmación. El envío es atómico y compara las revisiones originales. La protección de déficit se evalúa antes de las reglas configurables. Las propuestas quedan sujetas al plan maestro. La aplicación nunca cambia el plan automáticamente.

### Conflictos y continuidad entre clientes

En **Sincronización** revisa el cambio local antes de reintentar. Las escrituras rechazadas y sus dependencias quedan separadas de los valores que muestra el diario. Los cambios independientes pueden seguir avanzando. Descartar requiere confirmar el conjunto revisado. Si la cola cambió, vuelve a abrirla. Evita copiar datos del detalle en informes públicos.

Para repetir los casos detectados en la revisión adversarial, usa dos sesiones de prueba y fechas desechables. Conserva la cola y los recibos originales.

1. Modifica dos veces una misma entrada sin conexión, añade otra y cambia la primera en otra sesión. Tras reconectar, verifica gramos confirmados en Hoy, la segunda entrada en el servidor y las correcciones pendientes en Sincronización. Comprueba que una plantilla añadida desde otra sesión sobrevive al conflicto.
2. Registra 250 ml con una bebida mineral llamada Agua en el catálogo. Deben aparecer 250 ml de agua simple sin añadir sodio de la bebida. Prueba también cancelar un alta desde una sección de ayer y abrir una nueva desde Alimentos hoy.
3. Con una fecha sin descargar, captura una medida sin red, corrígela y reinicia. Comprueba que al reconectar se conserva el identificador de la fila previa y sus demás medidas. Si otro cliente escribió en el mismo campo, comprueba que siga disponible para revisión. Repite con una foto como único cambio pendiente al salir.
4. Crea y corrige una fecha específica antes de reconectar. Verifica la última cantidad. Prueba también una fase de siete días, la separación de un día, una pausa de reglas y el historial de una fase cerrada.
5. Compara 90 días con solo tres mediciones aisladas y una referencia puntual. Para fibra con tres observaciones de 5 g parciales, 10 g y 30 g, comprueba una mediana observada de 10 g con cobertura parcial y sin adherencia concluyente.

### Pruebas para Claude Code

Conserva la [batería de regresión](../docs/REVISION-INTEGRAL.md#uso-de-la-batería) y sus 68 identificadores. En Android usa el emulador para datos sintéticos y el dispositivo de Alberto para permisos, teclado, TalkBack, ajustes del sistema, cámara, almacenamiento, red y relanzamiento. Para A-07 comprueba la actualización firmada sobre la instalación anterior. La renovación de firma de siete días corresponde a iOS. Para cada caso guarda el entorno, datos sintéticos, pasos, resultado y evidencia sin datos personales. Identifica los casos sin ejecutar. La auditoría previa de Apple sigue con su corte original.

| Identificadores | Evidencia automatizada y controles a completar |
| --- | --- |
| X-01 a X-04, AX-01 a AX-03 | Comparar cierre externo, gestos, confirmaciones, teclado y escalado con las escenas del iPhone. Repetir en dispositivo con lector de pantalla y texto grande. |
| T-01 a T-13, Q-01 a Q-07 | TodayTest, JournalDataTest, JournalStoreTest, SessionTest, ConflictRecoveryTest, SyncConflictsTest y pruebas de proyección. Además comprobar interrupción de red real, concurrencia entre clientes y reconciliación por cuenta. |
| F-01 a F-08, R-01 a R-06 | CatalogParityTest y CatalogFlowsTest. Completar foto, archivo, servidor, cuota y reapertura en otra sesión. |
| O-01 a O-05 | GoalsTest, ScreensTest y AppFlowTest. Probar dos ediciones concurrentes en una fase de prueba y comprobar que la obsoleta queda identificada. |
| D-01 a D-05, M-01 a M-06 | ProgressDataTest y ProgressScreensTest. Ver las verificaciones por caso de [Progreso](PROGRESS.md). |
| A-01 a A-07, S-01 a S-04 | LoginTest, SessionTest, AndroidStringsTest y AppFlowTest. Verificar permisos, contraseña, avatar, cuentas, sesión caducada, huella de contrato, actualización y controles de seguridad en los entornos autorizados. |

Las capturas de AppFlowTest usan anchos lógicos de 375, 768 y 1280 dp en un mismo emulador. Las tipografías y el contrato se comparten con el cliente Apple. El escenario de navegación reproduce el menú de DemoData.swift de iPhone para hoy y los siete días cerrados anteriores. Comprueba 151.6 kcal por 100 g de avena con yogur, 398.7 kcal del día antes de redondear la tarjeta, 350 ml de agua de hoy y 2450 ml en la semana. El calendario del emulador determina las fechas. El acceso local de depuración de iPhone no forma parte del APK de distribución. Los selectores de fechas y documentos, el teclado, los permisos, la navegación atrás y TalkBack dependen de Android. Para comparar, usa los mismos datos, fecha, idioma, tema y tamaño de texto. Compara también el resultado de cada operación tras cerrar y reabrir.

## Datos y compilación

`Store.kt` usa Auth y PostgREST con el esquema nutri, los permisos del usuario y las vistas SQL existentes. La sesión se cifra con Android Keystore. Caché y cola residen en el almacenamiento privado sin copias de seguridad, separados por dueño. Cerrar sesión retira la sesión local y conserva los pendientes solo para esa cuenta. El catálogo se reemplaza por lotes completos. Los cambios de Hoy se guardan localmente antes de llamar a `offline_mutation`. Las mutaciones de catálogo, metas, preferencias y medidas usan recibos y controles de versión. Las fotos de progreso tienen su propia cola. Ante un conflicto, abre Sincronización y conserva el cambio hasta comparar con la otra sesión. No hay sincronización permanente con la app cerrada.

[El workflow](../.github/workflows/android.yml) se ejecuta en cambios de Android sobre main o manualmente. Usa Node para calcular la huella del contrato, JDK 17, Gradle 8.11.1 y SDK 35. Primero ejecuta pruebas JVM, lint y pruebas instrumentadas en emulador Android 35 con configuración sintética. El trabajo de release usa exclusivamente la URL y clave pública del cliente y firma el APK después de las pruebas. Las credenciales de firma se suministran por los secretos de Actions `ANDROID_KEYSTORE_BASE64` y `ANDROID_KEYSTORE_PASSWORD`. No copies el almacén de claves al repositorio. El certificado SHA-256 esperado está fijado en el workflow y el instalador. El número de ejecución es el versionCode. El artefacto `nutri-android` conserva APK y checksum durante 90 días.

El emulador cubre una configuración de prueba. Solo la ejecución de la lista física anterior puede acreditar el funcionamiento en un teléfono concreto.
