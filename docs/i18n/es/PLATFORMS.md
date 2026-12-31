# Plataformas e instalación

HentaiPark nació como una aplicación exclusiva para teléfonos Android. **La versión para teléfonos Android sigue siendo la única que recomiendo para el uso diario.** Es la única cuya interfaz y manejo he probado y afinado en dispositivos reales. La versión para tabletas Android y todos los demás clientes siguen en fase de prototipo.

<a id="android"></a>

## Teléfonos Android

El APK requiere Android 7.0 o posterior. En la mayoría de los teléfonos corresponde `arm64-v8a`.

## Tabletas Android

Se usan los mismos APK que en los teléfonos. Elige el de la arquitectura de tu dispositivo. La interfaz y los controles de la tableta siguen en pruebas.

<a id="ios"></a>

## iPhone

Se necesita iOS 15 o posterior. Firma el IPA antes de instalarlo; los archivos `unsigned` requieren una nueva firma. La instalación depende del perfil de aprovisionamiento. Al actualizar, conserva el identificador del paquete y la identidad de firma para mantener el acceso a los datos y al llavero. No se pueden instalar actualizaciones desde la aplicación.

iOS puede suspender descargas, grabaciones y traducciones en segundo plano. Mantén la aplicación abierta durante tareas largas. El sistema programa las comprobaciones de suscripciones y puede detenerlas si fuerzas el cierre. El HLS sin conexión conserva la lista y los segmentos. Los juegos HTML requieren iOS 17 para aislar las partidas. Los juegos Flash compatibles pueden usar el reproductor Ruffle del mismo origen proporcionado por el sitio (sin pruebas en dispositivos) y los marcos de otro origen pueden no recibir las teclas virtuales. El bloqueo oculta la vista previa del selector de aplicaciones. No hay bloqueo general de capturas, cambio de página con las teclas de volumen ni selección manual de la frecuencia de refresco. Algunas verificaciones no se pueden completar en iOS; la reproducción y las descargas dependen de los formatos admitidos.

### Instalación mediante sideload

Instala [Sideloadly](https://sideloadly.io/) en el ordenador. En Windows también necesitas las versiones de escritorio de iTunes e iCloud. Si tienes las versiones de Microsoft Store, desinstálalas primero. Instala ambos programas desde los enlaces de Apple en la sección de descargas para Windows de Sideloadly.

Antes de usar herramientas de firma, comprueba que proceden de fuentes oficiales o fiables; los pasos con Apple ID gratuito a continuación piden tu Apple ID y contraseña.

1. Descarga al ordenador el IPA cuyo nombre de archivo contiene `unsigned`.
2. Conecta el iPhone con un cable y acepta confiar en el ordenador desde el teléfono.
3. Abre Sideloadly, selecciona el IPA, introduce tu Apple ID (se recomienda uno con formato de correo), pulsa Start, introduce la contraseña cuando se solicite y espera a que termine la instalación.
4. En el iPhone, confía en el certificado de desarrollador en Ajustes → General → VPN y gestión de dispositivos (Perfiles y gestión de dispositivos en versiones anteriores).
5. En iOS 16 o posterior, activa el modo de desarrollador en Ajustes → Privacidad y seguridad → Modo de desarrollador y sigue el aviso para reiniciar y confirmar.

Las apps firmadas con un Apple ID gratuito suelen caducar a los 7 días y hay que volver a firmarlas con el mismo Apple ID. Mantén la misma identidad de firma al sobrescribir la instalación para conservar los datos. Algunos sitios requieren una conexión de red capaz de acceder al sitio original.

Otros métodos de instalación:

- [TrollStore](https://github.com/opa334/TrollStore): solo funciona en las versiones del sistema compatibles. Descarga el IPA en el teléfono y usa Compartir → TrollStore para instalarlo sin volver a firmarlo.
- Certificado de pago o cuenta de Apple Developer: firma e instala en el teléfono con una herramienta como Feather o ESign usando el certificado; la disponibilidad depende de la validez del certificado. Usa solo herramientas de fuentes fiables.

## iPad

En iPadOS 15 o posterior se puede probar el mismo IPA que en iPhone. Consulta el [apartado de iPhone](#ios) para la firma y las limitaciones de las tareas en segundo plano y los formatos multimedia.

## macOS

El ZIP universal de vista previa para macOS 12 o posterior admite Apple silicon e Intel. Cuenta con firma ad hoc y aún no tiene la certificación de Apple.

La app protege las sesiones de los sitios con la clave del llavero `com.hentaipark.hentaiPark.site-storage`. Tras actualizar la versión con firma ad hoc, macOS puede volver a solicitar acceso. Si confías en la app instalada, puedes elegir «Permitir siempre» en el aviso del sistema. Si eliminas esta clave, podrías perder el acceso a los datos cifrados.

## Windows

En Windows, elige el instalador o el ZIP portátil para x64 o ARM64 según tu dispositivo. Descomprime el ZIP portátil para ejecutarlo. Los archivos marcados como `unsigned` no están firmados. Las copias de Windows incluyen anotaciones, recursos de la taberna y conversaciones. Las sesiones de los sitios son opcionales. Conserva el original y comprueba los pasajes y conversaciones restaurados. La aplicación necesita Microsoft Edge WebView2 en el sistema. Si falta, no se carga ningún sitio y un aviso en la parte inferior de la ventana explica el motivo y ofrece un botón de descarga.

## Linux

La versión preliminar GTK permite explorar, leer y descargar. Usa GStreamer para la reproducción y WebKitGTK para iniciar sesión. Solo se ha probado un `.deb` compilado localmente en Ubuntu 26.04 x86_64. Quedan por verificar otras distribuciones, arquitecturas y la paridad funcional de escritorio. Consulta la [guía de compilación y limitaciones](../../linux/DEVELOPMENT.md).

## Web

Puedes [alojarla en tu servidor](../../../clients/web/DEPLOYMENT.md) para una persona. El acceso remoto requiere una credencial de la instancia. Se recomienda HTTPS. En una red privada de confianza también se puede usar HTTP. Los clientes no se sincronizan automáticamente. Web admite JSON y `.parkbak`. Las secciones compartidas de .parkbak incluyen colecciones, historial, progreso, notas, suscripciones, recursos y conversaciones de la taberna, ajustes comunes y sesiones opcionales. Consulta los elementos omitidos en el informe. Comprueba los favoritos y el progreso tras la importación y guarda por separado los archivos descargados.

<a id="updates"></a>

## Actualizaciones de la aplicación y los complementos

Busca actualizaciones en Ajustes → Acerca de y revisa los complementos en la gestión de sitios. Puedes desactivar la comprobación al iniciar. Android y Linux entregan el paquete verificado al sistema. Windows abre el instalador o actualiza y reinicia la versión portátil con permisos de escritura, conservando `data`. En iPhone y iPad, comparte o exporta el IPA y vuelve a firmarlo. En macOS, `/Applications/HentaiPark.app` permite abrir el PKG sin firmar. Usa el ZIP en otras ubicaciones o si se bloquea la instalación. Web permite solicitar una actualización si se configura la [tarea del servidor](../../../clients/web/DEPLOYMENT.md#从-web-请求-docker-升级). De lo contrario, la realiza el administrador.
