# Copia el firmware sketch_oct22a al repositorio antes de hacer un commit.
# La ruta de abajo es la carpeta donde se edita el sketch en este PC.
$src = "D:\descargas\code AI\PruebaWiFi\sketch_oct22a\sketch_oct22a.ino"
$dst = Join-Path $PSScriptRoot "..\esp32\sketch_oct22a.ino"

if (-not (Test-Path $src)) {
    Write-Error "No se encontro el sketch en $src"
    exit 1
}
Copy-Item -Path $src -Destination $dst -Force
Write-Host "Firmware actualizado en $dst"
