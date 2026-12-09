# Super Bomberman 5 Online (Web Móvil + Netplay)

Aplicación web diseñada para jugar **Super Bomberman 5** (y otros juegos de SNES) online con amigos desde el celular o PC usando **EmulatorJS** + un servidor **Netplay** compatible (WebRTC + Socket.IO) con soporte **Multitap hasta 5 jugadores**.

> **Nota legal:** Este repositorio **no contiene ninguna ROM**. Cada jugador carga su propia copia de `BOMBER5.SMC` localmente en su navegador (se guarda en `IndexedDB` del dispositivo y nunca se sube a ningún servidor).

---

## Cómo publicarlo gratis online (Render — 1 solo paso)

Este proyecto incluye `render.yaml`, así que el mismo servicio sirve **tanto la página web como el servidor Netplay** en una sola URL:

1. Entra a [https://dashboard.render.com](https://dashboard.render.com) e inicia sesión con tu cuenta de GitHub.
2. Haz clic en **New +** → **Blueprint** (o **Web Service**).
3. Selecciona este repositorio (`super-bomberman-5-online`) y confirma el despliegue en el plan **Free**.
4. En ~1 minuto tendrás tu enlace público, por ejemplo:
   `https://super-bomberman-5-online.onrender.com`
5. ¡Comparte ese enlace y tu archivo `BOMBER5.SMC` con tus amigos!

*(Nota: En el plan gratuito de Render, el servidor se "duerme" tras 15 minutos sin uso y tarda unos 30 segundos en despertar al abrir la página).*

---

## Cómo jugar con tus amigos desde el celular

1. Todos abren el enlace en **Chrome (Android)** o **Safari (iPhone)**.
2. Cada jugador selecciona su archivo `BOMBER5.SMC` (debe ser exactamente el mismo archivo para todos). Queda guardado en el navegador para la próxima vez.
3. Dentro del emulador, abren el menú de **Netplay** (ícono de globo/red 🌐):
   * **Jugador 1 (Host):** crea una sala con nombre y (opcional) contraseña.
   * **Amigos:** buscan la sala y se unen.
4. En *Super Bomberman 5*, entren a **BATTLE GAME** para jugar hasta **5 jugadores** en simultáneo.

---

## Probar en tu PC (local / Wi-Fi)

```bash
npm install
npm start
```

Abre `http://localhost:3000` en tu navegador (o `http://<TU_IP_LOCAL>:3000` desde los celulares conectados al mismo Wi-Fi).
