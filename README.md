# Monitor IoT

Aplicación Android del proyecto de monitoreo ambiental. El teléfono Android conecta por Bluetooth clásico con dos nodos Arduino: uno transmite temperatura y humedad y el otro recibe instrucciones para actualizar la pantalla LCD y controlar el LED de alarma.

## Funciones

- Inicio de sesión con cuentas locales.
- Lecturas ambientales en tiempo real y almacenamiento local del historial con SQLite.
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

Las credenciales y las lecturas se almacenan localmente en el teléfono. El historial conserva los datos ya recibidos aunque no haya conexión a Internet; el prototipo no sincroniza esos registros con un servidor.

## Verificación después de los cambios

Desde PowerShell, en la raíz del repositorio:

```powershell
.\gradlew.bat assembleDebug lintDebug testDebugUnitTest
```

Probar en Android 7 (API 24/25) y en una versión reciente: crear cuenta, iniciar/cerrar sesión, cambiar tema y umbral (incluido 28 °C), abrir/cerrar el teclado y consultar/limpiar el historial. Con los dos HC-05 emparejados, comprobar conexión individual y conjunta, lecturas SENS, órdenes ACT, confirmaciones ACK y desconexión/reconexión. El protocolo y las terminaciones MAC del prototipo se mantienen.

No se debe publicar una APK hasta completar estas comprobaciones.
