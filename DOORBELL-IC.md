# Doorbell-IC

Egen build av [Linhome](https://gitlab.linphone.org/BC/public/linhome-android) (© Belledonne Communications, GPLv3)
för familjen Paasovaaras dörrklocka (Axis I8116-E → Flexisip → telefonerna).

**Varför en egen build:** Linhome från Play kan inte väckas med push av en egen SIP-server, eftersom push-nycklarna hör till
Belledonnes Firebase-projekt. Den här builden använder ett eget Firebase-projekt, och vår Flexisip skickar push själv.

## Ändringar mot upstream (grenen `upstream-master`)
- Paket-id `se.paasovaara.doorbellic`, namnet "Doorbell-IC"
- Push tillåten för SIP-konton (`push_notification_allowed=1`, `LoginSipAccountViewModel`), ingen push-gateway hos Belledonne
- STUN `turn.paasovaara.se`, förvald domän `voip.paasovaara.se`
- Signeringsuppgifter läses från en fil utanför repot (`-PkeystoreProps=...`)
- Undermodulen `linhome-shared-themes` pekar på Belledonnes GitLab

`google-services.json`, signeringsnyckeln och lösenorden finns inte i repot. De läggs in av byggskriptet på byggservern
(homelab: `services/appbygge`).

## Licens
GPLv3, samma som upstream (se `LICENSE.txt`). Källkoden för varje byggd version finns i det här repot.
