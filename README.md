# Monitor IoT

Aplicación Android del proyecto de monitoreo ambiental. El teléfono Android conecta por Bluetooth clásico con dos nodos Arduino: uno transmite temperatura y humedad y el otro recibe instrucciones para actualizar la pantalla LCD y controlar el LED de alarma.

## Funciones

- Inicio de sesión con cuentas locales.
- Lecturas ambientales en tiempo real y almacenamiento local del historial con SQLite.
- Cola de lecturas en SQLite para sincronización con Cloud Firestore cuando vuelve Internet.
- Reintentos automáticos de conexión para los nodos HC-05.
- Conexión separada con el nodo sensor y el nodo actuador.
- Configuración del umbral de alarma entre 15 °C y 35 °C.
- Envío de instrucciones y recepción de confirmaciones del actuador.
- Interfaz con tema claro, oscuro o según el sistema.

## Abrir y compilar

1. Abre Android Studio y selecciona **Open**.
2. Elige la carpeta raíz que contiene este README y `settings.gradle.kts`.
3. Espera a que Android Studio sincronice Gradle y acepte la instalación de los componentes del SDK que solicite.
4. Para generar una APK de depuración, ejecuta la tarea `app > Tasks > build > assembleDebug`, o desde una terminal Windows en esta carpeta ejecuta `gradlew.bat assembleDebug`.

La APK de depuración se genera en `app/build/outputs/apk/debug/`. Los APK, las carpetas de compilación y la configuración local del SDK se excluyen del repositorio.

## Estructura principal

- `app/src/main/java/`: lógica Android y protocolo de comunicación.
- `app/src/main/assets/index.html`: interfaz del panel e historial.
- `app/src/main/res/`: recursos visuales y configuración de la aplicación.
- `app/src/test/`: pruebas unitarias.
- `app/src/androidTest/`: pruebas instrumentadas para Android.

## Comunicación del prototipo

El nodo sensor transmite mensajes con la forma `SENS|temperatura|humedad|OK`. La aplicación envía órdenes al actuador con una cabecera `ACT` y recibe confirmaciones `ACK`. La conexión Bluetooth utiliza los módulos HC-05 emparejados con el teléfono.

Las cuentas locales de acceso y el historial se conservan en el teléfono. Las lecturas nuevas se guardan primero en SQLite con un identificador estable y estado pendiente. WorkManager las envía a Cloud Firestore cuando el teléfono recupera Internet. Las lecturas históricas anteriores a esta actualización se conservan localmente y no se suben automáticamente. La autenticación de Firebase es anónima por instalación y no reemplaza las cuentas locales de la APK.

## Configurar la sincronización con Firebase

1. Registra la app Android `com.example.monitoriot` en un proyecto Firebase y descarga `google-services.json`.
2. Copia ese archivo a `app/google-services.json`. No se incluye en este repositorio.
3. Activa **Authentication > Sign-in method > Anonymous** y crea una base **Cloud Firestore**.
4. Publica las reglas incluidas en `firestore.rules`.
5. Compila e instala la APK. En Historial, la aplicación muestra cuántas lecturas nuevas siguen pendientes de envío.
6. Comprueba las lecturas bajo `users/{uid}/readings/{syncId}`. Repite la prueba sin Internet y verifica que la cola se envía cuando la conexión vuelve.

Sin `google-services.json` y sin configurar Firebase, el almacenamiento local sigue funcionando, pero la sincronización externa no se puede considerar operativa ni probada.

## Verificación después de los cambios

Desde PowerShell, en la raíz del repositorio:

```powershell
.\gradlew.bat assembleDebug lintDebug testDebugUnitTest
```

Probar en Android 7 (API 24/25) y en una versión reciente: crear cuenta, iniciar/cerrar sesión, cambiar tema y umbral (incluido 28 °C), abrir/cerrar el teclado y consultar/limpiar el historial. Con los dos HC-05 emparejados, comprobar conexión individual y conjunta, lecturas SENS, órdenes ACT, confirmaciones ACK y desconexión/reconexión. El protocolo y las terminaciones MAC del prototipo se mantienen.

No se debe publicar una APK hasta completar estas comprobaciones.
