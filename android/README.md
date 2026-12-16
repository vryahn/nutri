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

## Recorrido disponible

- **Hoy.** Fecha local, resumen, agua, búsqueda de alimentos y recetas, secciones, gramos, porciones y volumen con densidad explícita. La cola registra altas, ediciones y borrados. Deshacer conserva el identificador. La sincronización se intenta al guardar, al volver, al recuperar red con la app abierta y al pulsar Actualizar.
- **Catálogo.** Alterna Alimentos y Recetas. Busca por nombre o marca y pulsa una ficha para ver nutrientes por 100 g. Permite alta manual de alimentos en gramos con macros y cuatro micros opcionales, y recetas con ingredientes y peso cocido opcional. Requiere conexión para guardar.
- **Objetivos.** Consulta por fecha con prioridad de excepción, vigencia de fase y límites. La planificación continúa en los clientes existentes.
- **Resumen.** Totales diarios sincronizados de energía y macros en ventanas de 7, 30 y 90 días. Sin imputar días ausentes.
- **Medidas.** Peso, grasa corporal, cintura y nota por día. Pulsa Guardar medidas con conexión. Se preservan otros campos y se comprueba la versión antes de actualizar.

La beta está en español y sigue el tema del sistema. Quedan fuera de esta primera versión la paridad completa con iPhone, la captura por IA y fotos, importación y exportación, edición avanzada del catálogo, plantillas, reordenación, configuración de cuenta, edición de fases y gráficos avanzados. Usa la web para esas funciones. No hay cambios de esquema ni de reglas del plan.

## Datos y compilación

`Store.kt` usa Auth y PostgREST con el esquema nutri, los permisos del usuario y las vistas SQL existentes. La sesión se cifra con Android Keystore. Caché y cola residen en el almacenamiento privado sin copias de seguridad, separados por dueño. Cerrar sesión retira la sesión local y conserva los pendientes solo para esa cuenta. El catálogo se reemplaza por lotes completos. Los cambios de Hoy se guardan localmente antes de llamar a `offline_mutation`. Las altas del catálogo y Medidas esperan confirmación en línea. No hay sincronización permanente con la app cerrada.

[El workflow](../.github/workflows/android.yml) se ejecuta en cambios de Android sobre main o manualmente. Usa JDK 17, Gradle 8.11.1 y SDK 35. Primero ejecuta pruebas JVM, lint y pruebas instrumentadas en emulador Android 35 con configuración sintética. El trabajo de release usa exclusivamente la URL y clave pública del cliente y firma el APK después de las pruebas. Las credenciales de firma se suministran por los secretos de Actions `ANDROID_KEYSTORE_BASE64` y `ANDROID_KEYSTORE_PASSWORD`. No copies el almacén de claves al repositorio. El certificado SHA-256 esperado está fijado en el workflow y el instalador. El número de ejecución es el versionCode. El artefacto `nutri-android` conserva APK y checksum durante 90 días.

El emulador cubre una configuración de prueba. Solo la ejecución de la lista física anterior puede acreditar el funcionamiento en un teléfono concreto.
