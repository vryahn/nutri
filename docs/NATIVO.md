# Mantenimiento de Nutri para macOS y iPhone

[Manual de Nutri](README.md)

Para instalar o renovar la beta, sigue la guía de tu plataforma. Esta página reúne las rutas de código, las pruebas y el diagnóstico comunes. [Instalación en macOS](../macos/README.md) · [Instalación en iPhone](../ios/README.md)

## Dónde hacer el cambio

| Capa | Punto de entrada |
| --- | --- |
| macOS 14+ | SwiftPM 5.10 o posterior. `Nutri` compila la app y `NutriChecks` ejecuta las pruebas de núcleo. `build-app.sh` crea el bundle `Nutri.app`. [Package.swift](../macos/Package.swift) · [Empaquetado](../macos/scripts/build-app.sh) |
| iOS 17+ | El esquema compartido `Nutri` de Xcode contiene el target de app `Nutri` y las pruebas `NutriUITests`. La app compila los archivos de `macos/Sources/NutriApp` referenciados por el proyecto y enlaza `NutriCore` mediante el paquete local `../macos`. Al agregar un archivo de UI, comprueba que pertenece también al target del iPhone. [Proyecto Xcode](../ios/Nutri.xcodeproj/project.pbxproj) · [Esquema](../ios/Nutri.xcodeproj/xcshareddata/xcschemes/Nutri.xcscheme) |
| SwiftUI compartido | `NutriApp.swift` arranca `Store` y presenta Hoy, Alimentos, Recetas, Objetivos, Dashboard y Medidas, además de Ajustes. `DesignSystem.swift` concentra la paleta, tipografía e iconos. [Vistas](../macos/Sources/NutriApp) |
| Adaptadores | `Platform.swift` resuelve imágenes AppKit/UIKit, tamaños táctiles y teclados. `SharedViews.swift` y `FeatureHelpers.swift` adaptan importación, exportación y selección de fotos. `Camera.swift` pide permiso y captura en iOS. [Plataforma](../macos/Sources/NutriApp/Platform.swift) · [Vistas compartidas](../macos/Sources/NutriApp/SharedViews.swift) · [Archivos y fotos](../macos/Sources/NutriApp/FeatureHelpers.swift) · [Cámara](../macos/Sources/NutriApp/Camera.swift) |
| `NutriCore` | `Domain.swift` y `Rules.swift` calculan nutrición y reglas de fase. `CSV.swift` y `JSONValue.swift` decodifican entradas. `Supabase.swift` implementa sesión, REST/RPC del esquema `nutri`, Storage y el proxy de IA. `Outbox.swift` persiste la caché y las operaciones de bitácora. [Núcleo Swift](../macos/Sources/NutriCore) |

Los tres clientes comparten Supabase y sus políticas de acceso. La nutrición de catálogo se expresa por 100 g y las cantidades persistidas, en gramos. Conserva cero y desconocido como valores distintos, exige densidad explícita para normalizar ml y consulta las vistas SQL para los registros sincronizados. Objetivos refleja el plan maestro aprobado de Anthropometry y las reglas de fase generan propuestas para revisión. [Reglas del repositorio](../AGENTS.md) · [Dominio Swift](../macos/Sources/NutriCore/Domain.swift) · [Matriz de paridad](../macos/PARITY.md)

El diseño compacto de Hoy, la sección Progreso y la hoja de registro a altura grande aprovechan la navegación, las áreas seguras y el teclado de iPhone. En web/PWA, React ofrece navegación y hojas responsivas. En macOS, SwiftUI presenta la barra lateral y los editores en línea según el ancho de la ventana. Las tres interfaces permiten registrar y corregir comidas, consultar e ingresar agua y buscar o filtrar el catálogo. [Recorridos por módulo](MODULOS.md)

En macOS y iPhone, **Configuración → Conectar agente de IA** abre `/agentes` en el navegador predeterminado (Safari si es el predeterminado en iPhone). El navegador usa su propia sesión de Nutri, independiente de la sesión de la app. El 2026-11-22 la build Debug firmada se instaló y abrió en un iPhone Air físico; la suite XCUITest corre en CI (ios.yml) porque el Mac local no tenía runtimes de simulador. Falta confirmar a mano que tocar la fila abre Safari en `/agentes`. [Configuración nativa](../macos/Sources/NutriApp/SettingsView.swift) · [Guía web](../src/pages/Agents.jsx)

## Contratos y oráculos

- La barra contextual de iPhone mantiene las cinco pestañas y el **+** al desplazar el contenido. En iOS 27 usa el selector UIKit con Liquid Glass y en iOS 17 a 26 usa el selector SwiftUI. Las vistas de cada sección conservan su estado en `TabView`. La barra se oculta con las hojas de Hoy o el teclado, y cada pantalla reserva espacio para llevar el último elemento por encima de los botones. En macOS, una ventana amplia reúne los destinos y la acción contextual en la barra lateral. Una ventana estrecha mantiene las pestañas inferiores y el **+** en el encabezado. [Barra contextual](../macos/Sources/NutriApp/NutriApp.swift)
- El resumen compacto de iPhone presenta sodio y potasio con sus referencias para la fecha y destaca el sodio bajo en rojo. El resumen principal de macOS y el detalle de Hoy en iPhone siguen siendo configurables. Ambos muestran sodio y potasio en las tarjetas de ingesta y conservan sus gestos y acciones de accesibilidad. [Hoy](../macos/Sources/NutriApp/TodayView.swift)
- La diferencia en vivo usa la suma del día con el borrador. Con cobertura completa muestra la diferencia frente a los límites. Con cobertura parcial muestra la suma observada con su unidad y la etiqueta **Parcial**, conservando el rojo para sodio bajo. **Sin dato** identifica un nutriente desconocido. El caso de interfaz verificó en un iPhone Air físico que, dentro de la vista previa, el sodio parcial cambia de 86 a 89 mg al pasar de 15 a 150 g de avena. [Caso de interfaz](../ios/NutriUITests/NutriUITests.swift)
- Medidas y las gráficas de Dashboard de macOS y iPhone usan la etiqueta **FFMI sin normalizar**. La ayuda de Medidas identifica el peso y la grasa registrados y la altura del Perfil como insumos. Anthropometry registra el FFMI normalizado de la BIA. Configuración y el editor de Objetivos presentan los 1,500 mg de sodio como piso operativo de Nutri. [Medidas](../macos/Sources/NutriApp/BodyView.swift) · [Configuración](../macos/Sources/NutriApp/SettingsView.swift)

- `sync-domain.mjs` genera `Contracts.json` a partir de `domain.js`, `i18n.js` y los prompts de alimentos y recetas de `ai.js`. Los dos clientes leen ese recurso. Regenera el archivo cuando cambie alguna fuente y revisa el diff. [Generador](../macos/scripts/sync-domain.mjs) · [Contrato](../macos/Sources/NutriCore/Resources/Contracts.json) · [Consumo de prompts](../macos/Sources/NutriApp/CatalogAI.swift)
- Los oráculos de `web-domain.json` fijan entradas y salidas de funciones concretas. `check-web-oracles.mjs` compara JavaScript contra esos resultados y `NutriChecks` consume el mismo fixture en Swift. Si cambia un resultado esperado, comprueba primero si se trata de una modificación de dominio aprobada o una diferencia de cálculo ya documentada, como el redondeo SQL. [Fixture](../macos/Tests/NutriChecks/Fixtures/web-domain.json) · [Verificador JS](../macos/scripts/check-web-oracles.mjs) · [Verificador Swift](../macos/Tests/NutriChecks/NutriChecks.swift)
- La huella SHA-256 truncada cubre `Contracts.json`, `api/ai.js` y las migraciones SQL incrementales ordenadas. Vite la publica en `/native-contract.json` y cada bundle la incorpora en `Info.plist`. `Store` comprueba la huella publicada al iniciar con sesión y conexión, y muestra el aviso si recibe otra. iOS calcula la misma huella en Python para que Xcode pueda compilar sin Node. [Cálculo JS](../scripts/native-contract.mjs) · [Vite](../vite.config.js) · [Cálculo iOS](../ios/scripts/write_info.py) · [Store](../macos/Sources/NutriApp/Store.swift)

## Pruebas y builds desde la raíz

Ejecuta los checks locales primero. Usa Node 24 como CI. `sync-domain.mjs` escribe el contrato versionado y se ejecuta cuando corresponda regenerarlo.

```sh
node macos/scripts/check-web-oracles.mjs
test "$(python3 ios/scripts/write_info.py --contract)" = "$(node scripts/native-contract.mjs)"
swift run --package-path macos NutriChecks
swift run --package-path macos Nutri --module-checks
swift build --package-path macos -c release
NUTRI_SNAPSHOT_STATES=1 swift run --package-path macos Nutri --snapshot-checks
```

Para reproducir las pruebas táctiles, usa un iPhone SE de tercera generación si está disponible. Copia su UDID de `simctl` y desactiva el teclado físico del simulador para comprobar el teclado en pantalla. `NUTRI_IOS_UI_TESTING=YES` genera configuración sintética exclusiva de Debug en simulador. [Pruebas XCUITest](../ios/NutriUITests/NutriUITests.swift) · [Configuración de pruebas](../ios/scripts/write_info.py)

```sh
xcrun simctl list devices available
defaults write com.apple.iphonesimulator ConnectHardwareKeyboard -bool false
xcodebuild -project ios/Nutri.xcodeproj -scheme Nutri -destination 'id=UDID_DEL_SIMULADOR' -parallel-testing-enabled NO NUTRI_IOS_UI_TESTING=YES test
```

Para comprobar que Release compila para iPhone con la configuración pública del `.env` local, ejecuta lo siguiente. Para instalar, sigue el flujo de firma personal de la guía iOS.

```sh
xcodebuild -project ios/Nutri.xcodeproj -scheme Nutri -configuration Release -destination 'generic/platform=iOS' CODE_SIGNING_ALLOWED=NO build
```

| Prueba | Datos y comprobación |
| --- | --- |
| `NutriChecks` y `--module-checks` | Dominio, transporte sintético y lógica de módulos. `swift run --package-path macos NutriChecks --keychain` agrega el ciclo de una sesión sintética en Keychain. [Pruebas del núcleo](../macos/Tests/NutriChecks/NutriChecks.swift) · [Pruebas de módulos](../macos/Sources/NutriApp/ModuleChecks.swift) |
| Renders macOS y XCUITest iOS | `DemoData.swift` provee datos sintéticos locales. Los renders de macOS cubren seis módulos, temas claro y oscuro y 390/768/1280 puntos por defecto. `NUTRI_SNAPSHOT_DIR` cambia la salida y `NUTRI_SNAPSHOT_FIXTURE` acepta un JSON sintético creado con `python3 macos/scripts/capture-demo-fixture.py .env RUTA_JSON`. Ese script abre una demo anónima en Supabase y ejecuta `seed_demo`. XCUITest activa la demo local con `--ios-ui-demo` y sí ejecuta gestos y pulsaciones. [Datos locales](../macos/Sources/NutriApp/DemoData.swift) · [Renders](../macos/Sources/NutriApp/SnapshotChecks.swift) · [Captura de fixture](../macos/scripts/capture-demo-fixture.py) |
| Integración Supabase | `python3 macos/scripts/check-live.py .env` comprueba inicio de sesión, lecturas, renovación, aislamiento y cierre con una cuenta de prueba designada. `--write-fixtures` escribe registros identificables y comprueba su limpieza, incluida una imagen privada. Mantén los archivos de configuración fuera del repositorio y usa datos sintéticos en evidencias compartidas. [Runner](../macos/scripts/check-live.py) · [Pruebas de escritura](../macos/Tests/NutriChecks/LiveWriteChecks.swift) |

CI de macOS comprueba el contrato generado, oráculos, núcleo, módulos y compilación Release. CI de iOS compara ambas huellas, corre XCUITest en iPhone SE simulado de 375 puntos, exporta sus adjuntos sintéticos y compila Release para `generic/platform=iOS` con firma desactivada. La instalación firmada, el permiso y la captura de cámara, la fototeca y la red móvil requieren verificación en iPhone físico. En Mac, usa la app abierta para comprobar teclado, ratón y arrastre. [Workflow macOS](../.github/workflows/macos.yml) · [Workflow iOS](../.github/workflows/ios.yml)

Para verificar una reparación de CI, el monitor ejecuta **Verify iPhone repair** desde `main` para uno o dos métodos de `NutriUITests`. Cada ejecución usa el SHA indicado, Xcode 16.4 y el simulador iPhone SE de tercera generación con iOS 18.5. La variante `baseline` registra el resultado original de los métodos seleccionados. La variante `candidate` aplica en el runner un reemplazo acotado a un archivo de presentación Swift y exige que pasen todos los métodos seleccionados. El artefacto `ios-repair-evidence` conserva los resultados, la correlación y la huella del reemplazo. Una ejecución sin evidencia válida deja el resultado sin confirmar. El workflow tiene permisos de solo lectura y usa configuración sintética. Ejecuta `python3 -B .github/scripts/test_ios_repair.py` para comprobar el contrato sin simulador. [Workflow de verificación](../.github/workflows/ios-repair.yml)

**Arrastre con mouse en Hoy.** En el build Debug de macOS, abre **Probar con datos locales**. Arrastra **Avena con yogur** de Desayuno al encabezado de Cena. Muévela sobre **Frambuesas** para invertir el orden, cambia de día y vuelve para comprobar que se conserva. Suelta una tarjeta fuera de un destino y comprueba que se queda en su sitio. Haz clic en la tarjeta para abrir el editor. Comprueba que **Sin etiqueta** esté oculta mientras esté vacía y no haya arrastre. Arrastra una tarjeta a ese destino, comprueba que la sección quede visible y mueve la tarjeta a otra sección para que vuelva a ocultarse. El gesto de macOS resuelve el destino dentro de Hoy. iPhone conserva la pulsación larga de SwiftUI y web usa dnd-kit.

### Regresión táctil de iOS 1.0.0, compilación 3

- **Hoy.** Inicia el scroll hacia arriba y hacia abajo sobre el cuerpo de un registro y comprueba que la pantalla se desplace. Mantén pulsado el registro, suéltalo sobre el encabezado de otra comida y comprueba que aparezca en esa sección. Un toque abre el editor, un deslizamiento corto devuelve la tarjeta a su sitio y uno completo hacia la izquierda borra con opción de **Deshacer**. Toca el resumen fijo para volver a la tarjeta completa.
- **Alimentos y Recetas.** Comprueba que tocar una tarjeta abra el editor, que el catálogo compartido respete el propietario y que la revisión CSV siga accesible con el teclado abierto. En Recetas, verifica búsqueda de ingredientes mientras escribes, pegado, guardado y reapertura.
- **Objetivos, Dashboard y Medidas.** Desliza una fase para abrir confirmación y una fecha específica para probar **Deshacer**. Selecciona y quita la pausa de una regla en el calendario. En Dashboard toca un eje de la huella y verifica que se pueda deshacer el borrado de un rango guardado. En Medidas comprueba autoguardado al cambiar de día y las dos modalidades de importación, complementar o reemplazar.
- **Teclado.** `.decimalPad` para cantidades, medidas y porcentajes. `.numberPad` para días. `.numbersAndPunctuation` para deltas de carbohidratos que admiten signo. Prueba **Listo** (`keyboard.done`) con el teclado visible y comprueba que conserva el valor editado. En Mac comprueba ⌘1–⌘6, ⌘, y ⌘N en Hoy.

[Guía táctil](../ios/README.md#gestos-y-acciones-de-la-compilación-3) · [Casos XCUITest](../ios/NutriUITests/NutriUITests.swift) · [Adaptador de teclado](../macos/Sources/NutriApp/Platform.swift)

## Firma, datos locales y diagnóstico

**Configuración y firma.** Ambos empaquetados leen la URL de Supabase y la llave `sb_publishable_` del `.env` local o de `NUTRI_ENV_FILE`. En Mac, `macos/scripts/build-app.sh release` crea `macos/.build/app-release/Nutri.app` y `macos/scripts/install-app.sh` valida firma e identificador antes de reemplazar la instalación. La firma ad hoc puede volver a pedir acceso al llavero al recompilar. `NUTRI_SIGN_IDENTITY` permite usar una identidad estable. En iPhone, abre `ios/Nutri.xcodeproj` y ejecuta con firma automática y Personal Team sobre el dispositivo. Usa el mismo equipo e identificador al renovar la instalación para conservar la cola local. [Firma macOS](../macos/README.md#compilar-probar-e-instalar) · [Firma iPhone](../ios/README.md#instalar-en-tu-iphone)

**Caché y cola.** El llavero guarda la sesión con un servicio que incorpora el identificador del bundle y el host. `Application Support/NutriNative/<uid>/` guarda la caché y las operaciones pendientes dentro del espacio de la app. `Store.read` usa datos descargados ante una desconexión, un error de transporte o un 5xx. La sincronización de registros y preferencias se reanuda cuando vuelve la red o la app pasa a primer plano. Los errores transitorios reintentan con espera exponencial. Revisa los rechazos en la interfaz de sincronización. Los archivos de fotos y del avatar se preparan localmente, y sus rutas se confirman al completar la escritura correspondiente. [Sesión](../macos/Sources/NutriCore/Supabase.swift) · [Cola de registros](../macos/Sources/NutriCore/RecordOutbox.swift) · [Store compartido](../macos/Sources/NutriApp/Store.swift)

Al confirmar un cambio del catálogo, la app recalcula las ingestas descargadas y sus totales con los datos confirmados. Si faltan los ingredientes de una receta o las ingestas necesarias para calcular el total de un día, ese resultado vuelve a descargarse. Un conflicto al editar un alimento, receta o etiqueta existente permite seguir registrando con ese elemento. Una ingesta que depende de un alta rechazada requiere revisar esa alta. Las pruebas de módulos comprueban ambos casos al reabrir sin conexión. [Pruebas de módulos](../macos/Sources/NutriApp/ModuleChecks.swift)

**Catálogo de Hoy.** iPhone y macOS comparten la implementación Swift. Al activar una cuenta, Hoy lee su copia en disco con los alimentos, las recetas y sus nutrientes por 100 g. El catálogo se actualiza en segundo plano. Si se interrumpe una actualización, la última copia completa sigue disponible. Para verificarlo, abre la app con sesión y conexión, espera la descarga, vuelve a abrirla sin señal y selecciona una receta que nunca hayas consultado. Comprueba la porción, el aporte y el registro pendiente. Al reconectar debe aparecer una sola entrada con el mismo UUID. [Store](../macos/Sources/NutriApp/Store.swift) · [Editor de Hoy](../macos/Sources/NutriApp/TodayView.swift)

El 4 de diciembre de 2026 se verificó en una ventana de demostración de macOS la búsqueda sin acentos, la selección por teclado y el registro de 150 g. Las pruebas de módulos cubren la paginación, el aislamiento por cuenta y la reapertura de la cola sin datos nutricionales.

En iPhone, la prueba de catálogo de Hoy usa una cuenta sintética y la caché y la cola en disco de la app. Primero descarga el catálogo. Después cierra Nutri, simula la pérdida de conexión y registra una receta. Al volver a abrir Nutri comprueba el aporte y el estado pendiente. Al restablecer la conexión al servidor de prueba, exige que el registro conserve su identificador y aparezca una sola vez. [Prueba de interfaz](../ios/NutriUITests/NutriUITests.swift)

| Síntoma | Dónde mirar |
| --- | --- |
| Alimentos no refleja un cambio de otro cliente | Confirma que el cambio se guardó y que la cuenta tiene acceso. Con Alimentos visible y la app activa, prueba volver a primer plano, reconectar y esperar el refresco silencioso de 30 s. `FoodsView` consulta `Store.catalog(allowCached: false)` en refrescos silenciosos. El `flush()` de `Store` drena la cola de entradas. [Alimentos](../macos/Sources/NutriApp/FoodsView.swift) · [Store](../macos/Sources/NutriApp/Store.swift) |
| Registros pendientes o duplicados | Revisa el indicador de sincronización y el UUID. El reintento de una inserción duplicada consulta `entries` en el servidor con la sesión del propietario antes de darla por confirmada. Conserva la cola mientras investigas y verifica que el UUID final aparezca una sola vez. [Store](../macos/Sources/NutriApp/Store.swift) |
| Login falla después de compilar | Comprueba el `Info.plist` de la app real, la configuración pública y la firma. `swift run` sirve para checks locales y el bundle añade la configuración de sesión. Si persiste un error de Keychain, revisa el servicio sin exponer el contenido del ítem. [Empaquetado macOS](../macos/scripts/build-app.sh) · [Configuración iOS](../ios/scripts/write_info.py) · [Llavero](../macos/Sources/NutriCore/Supabase.swift) |
| Aviso de versión desactualizada | Compara la huella del bundle con `/native-contract.json` de la web desplegada. Revisa los cambios de contrato, proxy y migraciones entre ambas compilaciones antes de generar o instalar otra. [Huella](../scripts/native-contract.mjs) · [Comprobación en arranque](../macos/Sources/NutriApp/Store.swift) |
| Cámara o teclado ausente | Para cámara, comprueba permiso y disponibilidad en dispositivo físico. Para teclado, reproduce con el teclado en pantalla del simulador y vuelve a probar en hardware si el fallo es exclusivo del dispositivo. [Cámara](../macos/Sources/NutriApp/Camera.swift) · [Teclado](../macos/Sources/NutriApp/Platform.swift) |
