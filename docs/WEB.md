# Desarrollo y operación de la web

[Manual de Nutri](README.md) · [Recorridos por pantalla](MODULOS.md) · [Datos e integraciones](DATOS-E-INTEGRACIONES.md) · [Clientes nativos](NATIVO.md)

Al cerrar sesión, la web comprueba las ingestas y fotos por sincronizar. La persona puede cancelar o confirmar la salida. La caché del diario y del catálogo se separa por cuenta. Al actualizar una instalación antigua se recuperan las filas cuya titularidad puede verificarse. El cierre de la sesión conserva las operaciones del usuario registrado para reintentarlas al volver a entrar en esa cuenta.

Al deshacer el borrado de un alimento propio, la web restaura la fila que devolvió el servidor, con su identificador, fecha y datos del catálogo. El índice de búsqueda semántica se actualiza después del guardado cuando nombre y marca todavía coinciden.

## Arranque en un checkout existente

Usa Node 24 según [.nvmrc](../.nvmrc) y los scripts de [package.json](../package.json). En la raíz, configura el archivo local `.env` con `VITE_SUPABASE_URL` y `VITE_SUPABASE_ANON_KEY`. La segunda variable recibe la clave publicable del proyecto de pruebas. El [ejemplo de entorno](../.env.example) enumera opciones locales. Un checkout que ya apunta a un backend configurado puede consumirlo directamente. Para aprovisionar una instancia nueva consulta [datos y migraciones](DATOS-E-INTEGRACIONES.md).

```sh
npm ci
npm run dev
```

Vite usa el puerto 5173 de forma predeterminada. Puedes iniciar sesión con una cuenta de prueba o usar la demo. La demo web inicia una sesión anónima en Supabase y prepara datos de ese usuario. La demo local de la compilación Debug de iPhone usa fixtures en el dispositivo. El enlace web `/login?demo=1&lang=en` permite probar la demo en inglés. Para revisar la PWA generada, ejecuta `npm run build` y después `npm run preview`. El servidor de Vite desarrolla los archivos del frontend. Las funciones bajo `/api` pertenecen al despliegue Vercel. [Login](../src/pages/Login.jsx), [selector de idioma de demo](../src/lib/demo.js) y [configuración de Vite](../vite.config.js).

## Navegación y responsabilidades

| Desde dónde | Qué ocurre |
| --- | --- |
| [index.html](../index.html), [main.jsx](../src/main.jsx) | Arrancan tema y aplicación. El punto de entrada monta React, BrowserRouter y ErrorBoundary. Registra el service worker. En producción, si existe DSN, ErrorBoundary carga Sentry en paralelo y espera a que se configure el filtro de privacidad antes de enviar una excepción de React. La app puede abrir aunque ese módulo no esté disponible. |
| [App.jsx](../src/App.jsx) | Resuelve sesión y preferencias. Protege las rutas, conserva el destino al ir a login y compone la navegación. Hoy se abre en `/`. Alimentos, Recetas, Objetivos, Dashboard y Medidas tienen rutas propias. Los módulos secundarios se cargan por demanda y se precargan en reposo una vez autenticado y fuera de `/login`. Si falla la carga al abrir una ruta, se muestra la opción de recargar. |
| [Menú de sección](../src/lib/sectionMenu.js) y [menú de cuenta](../src/components/UserMenu.jsx) | La página publica sus acciones en «Más opciones». La cuenta agrupa perfil, región, configuración y contraseña. La barra inferior móvil y la barra lateral ofrecen los mismos destinos. |
| [Agents.jsx](../src/pages/Agents.jsx), [consentimiento](../src/pages/OAuthConsent.jsx) | El menú de cuenta abre la guía autenticada `/agentes`, que permite copiar los datos de conexión y revocar autorizaciones. `/oauth/consent` es la pantalla dedicada de consentimiento. El login conserva el destino, incluido el identificador de autorización. |
| [Landing pública](../public/about/index.html) | La landing en `/about` es estática y tiene su propia exclusión en el fallback de Workbox. Las reglas de entrada y discovery viven en [vercel.json](../vercel.json). |
| [supabase.js](../src/lib/supabase.js), [domain.js](../src/lib/domain.js) | El primero configura el cliente del esquema `nutri`. El segundo reúne unidades, micronutrientes, objetivos, cobertura y cálculos. Las páginas usan tablas, vistas y RPC con la identidad autenticada. El contrato externo se explica en [Datos e integraciones](DATOS-E-INTEGRACIONES.md). |

## Interfaz, idioma y entrada de datos

- En móvil, la barra inferior reúne los seis destinos y el **+** de la sección. El subrayado turquesa indica la pestaña activa. Las pestañas y el **+** se mantienen disponibles al desplazarte. En escritorio la acción aparece en la barra lateral. La barra fija y las tarjetas de ingesta se comprobaron en Chrome a 375, 768 y 1280 px con datos sintéticos. [Navegación](../src/App.jsx) · [Acciones de sección](../src/lib/sectionMenu.js)

- Conserva los tokens de tema en [index.css](../src/index.css) y [tailwind.config.js](../tailwind.config.js). Comprueba ancho de 375 px, escritorio, temas claro/oscuro, foco visible, navegación por teclado y reducción de movimiento en el flujo afectado. El menú de cuenta permite elegir tema de sistema. [Gestión del tema](../src/lib/theme.js).
- La cadena española sirve de clave de traducción. Las preferencias de idioma y unidades se recuperan por cuenta. La fecha del diario es local. Convierte las cantidades en el límite del formulario para que cambiar la unidad de presentación conserve los gramos almacenados. [Idioma y unidades](../src/lib/i18n.js), [selector de fecha](../src/lib/datePicker.js) y [campo de cantidad](../src/components/AmountField.jsx).
- Una tarjeta táctil puede abrir un editor, moverse verticalmente con la pantalla y aceptar un deslizamiento horizontal de borrado. Comprueba cada intención con una fila propia y otra protegida cuando aplique. En formularios revisa teclado adecuado al dato, cierre de la hoja, confirmación y deshacer. El [gesto web](../src/components/SwipeToDelete.jsx), la [hoja](../src/components/Sheet.jsx), la [confirmación](../src/components/ConfirmSheet.jsx) y el [aviso de deshacer](../src/components/UndoToast.jsx) son los puntos compartidos.
- El importador separa lectura de CSV, validación, resolución de alimento y escritura. Al cambiar columnas o separador decimal, verifica la plantilla, las filas válidas e inválidas, los mensajes y el resultado guardado. [Analizador](../src/lib/importer.js), [hoja de importación](../src/components/ImportSheet.jsx) y [pruebas](../src/lib/importer.test.js).

## Tres diagnósticos distintos cuando la web parece atrasada

| Síntoma | Recorrido de diagnóstico |
| --- | --- |
| Sigue apareciendo la interfaz de la versión anterior | Verifica el despliegue de Vercel y el service worker. Se comprueba al volver, reconectar, iniciar sesión y cada hora en una sesión larga. Cuando el nuevo worker toma el control, un cliente ya controlado recarga una vez. [main.jsx](../src/main.jsx) y [manifest y Workbox](../vite.config.js). |
| Un alimento modificado en otro dispositivo tarda en aparecer | La caché permite pintar el último catálogo y la consulta de Alimentos lo actualiza. Con la vista abierta comprueba regreso al primer plano, reconexión y refresco a los 30 s en línea. Verifica alta, cambio y borrado propios con dos sesiones de prueba y conserva la búsqueda activa. [Foods.jsx](../src/pages/Foods.jsx), [catálogo](../src/lib/catalog.js) y [caché](../src/lib/cache.js). |
| Una comida ya aparece en Hoy pero otro dispositivo aún no la recibe | Hoy proyecta operaciones pendientes sobre las filas remotas. La cola de `entries` persiste localmente y distingue al propietario. El UUID del cliente y el orden de las operaciones conservan altas, ediciones, movimientos y borrados al recuperar la red. Contrasta el indicador de pendientes y una lectura posterior del servidor. Antes de limpiar datos del navegador, comprueba si quedan escrituras locales. [Cola y envío](../src/lib/outbox.js), [pruebas de la cola](../src/lib/outbox.test.js) y [Hoy](../src/pages/Today.jsx). |

Al abrir la PWA con una sesión vigente, Hoy lee el catálogo guardado de esa cuenta. El primer acceso y la renovación de una sesión caducada requieren conexión. La primera descarga trae por páginas alimentos, recetas y la vista `recipe_per_100g`. Si una actualización se corta, el último catálogo completo sigue disponible. Para editar sin red, abre primero los registros cuyos detalles necesitas descargar. Para revisar una fase vigente, descarga también las revisiones que usa el editor. [Catálogo](../src/lib/catalog.js) · [Cola compartida](../src/lib/offline.js)

La web conserva las altas, ediciones y borrados en disco antes de enviarlos. El indicador de pendientes cubre las escrituras de registros y preferencias, y los rechazos que requieren intervención aparecen en **Revisar cambios**. La cola pertenece a la cuenta que la creó. Para verificar una escritura compartida, desconecta la red justo después de que el servidor guarde, vuelve a abrir la PWA todavía offline y confirma que conserva el cambio. Tras reconectar, verifica una sola operación aplicada y vuelve a leer el registro en otra sesión. [Cola compartida](../src/lib/offline.js) · [Contrato de confirmación](DATOS-E-INTEGRACIONES.md)

Hoy guarda cada operación de ingesta en IndexedDB por cuenta. La tarjeta se actualiza después de confirmar la transacción local. Si el navegador rechaza la escritura, el formulario muestra un error y conserva el borrador. Las pestañas de la misma cuenta comparten la cola. Al actualizar desde una instalación anterior, la cola de `localStorage` se conserva hasta confirmar su copia en IndexedDB. El cierre de sesión oculta los pendientes y deja su reenvío para el próximo acceso de esa cuenta.

Para probar dos pestañas, abre Hoy con la misma cuenta de prueba, corta la red y añade una ingesta distinta en cada pestaña. Edita o mueve una de ellas, cierra ambas y vuelve a abrir la PWA. Comprueba los dos UUID y el orden. Reconecta y confirma una sola ingesta por UUID. [Cola de Hoy](../src/lib/outbox.js) · [Persistencia](../src/lib/outboxStorage.js)

Medidas conserva un borrador por cuenta y fecha mientras hay capturas válidas sin confirmar. Si el guardado se interrumpe, al volver a abrir el día aparece el borrador con **Reintentar**. Nutri compara las medidas y la nota con los valores que estaban al editar. Ante un cambio remoto, conserva el borrador y ofrece **Descartar borrador y recargar** para revisar los valores confirmados. [Borradores de Medidas](../src/lib/bodyDraft.js)

Puedes arrastrar dentro de una sección o entre etiquetas con el mouse o manteniendo pulsada la tarjeta en una pantalla táctil. También puedes mover un registro nuevo que muestra la nube. El movimiento se conserva tras recargar sin conexión. Al reconectar, la cola envía primero el alta si aún falta confirmarla y después aplica cada movimiento en una sola transacción. El registro conserva su UUID y sus gramos. [Hoy](../src/pages/Today.jsx) · [Cola de entradas](../src/lib/outbox.js) · [RPC de orden](../supabase/migrations/028_reorder_entries.sql)

El 4 de diciembre de 2026 se comprobó en Chrome con 375, 768 y 1280 px que una búsqueda sin acentos conserva las filas al refrescar y acepta selección con teclado. La PWA recuperó una receta y su porción tras una recarga sin conexión. En una cuenta demo, una captura de 137 g se confirmó una sola vez en la vista del servidor, con las mismas 120.3 kcal mostradas en la fila pendiente. En una primera descarga lenta se comprobó la posición de la fila manteniendo pulsado el mouse mientras llegaban los nutrientes.

## Cómo comprobar y publicar

Desde la raíz, este es el mismo núcleo de validación que utiliza el [workflow web](../.github/workflows/ci.yml).

```sh
npm run lint
npm test
npm run build
```

Cuando un cambio toca el dominio, contrasta SQL, JavaScript y Swift con los [oráculos y pruebas nativos](NATIVO.md). Para cambios de extracción, consulta la [guía de evals](../evals/README.md) antes de usar proveedores reales. Para capturas o seeds revisa el [manual de scripts](../scripts/README.md) y elige una cuenta de prueba. En el navegador reproduce el gesto completo además de comprobar el valor final.

El build local y CI miden el JS referenciado por `index.html` y fallan si supera 250 000 bytes gzip o si no identifican la entrada. No se incluyen los módulos de carga diferida.

El push a `main` despliega en Vercel. Comprueba el estado de CI y del despliegue asociado al commit. El build publica `native-contract.json` junto al frontend. Una modificación compartida puede requerir distribuir otro binario para que el usuario reciba el cambio en macOS o iPhone. [Huella del contrato](../scripts/native-contract.mjs), [desarrollo nativo](NATIVO.md) y [manual de la beta](../ios/README.md).
