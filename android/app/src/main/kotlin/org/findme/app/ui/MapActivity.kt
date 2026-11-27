package org.findme.app.ui

import android.os.Bundle
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.PolygonOptions
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.findme.app.util.LogFile
import java.util.Locale

/**
 * Carte des positions du groupe : MapLibre Native (FOSS) + tuiles raster OpenStreetMap
 * (assets/osm-style.json, miroirs tile.openstreetmap.de / tileserver.memomaps.de).
 * Les positions reçues en extra sont des objets GeoJSON (Feature/Point) déjà déchiffrés (MLS).
 *
 * Chaque position est affichée avec un marqueur (date/heure + provider) et un cercle de
 * certitude dont le rayon = accuracy_m (rayon de confiance à 68 %), dessiné seulement s'il
 * reste lisible (≤ 1 km). Repris de ShareMyLoc (MapActivity), porté en Kotlin.
 */
class MapActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_POINTS = "points"
        private const val TAG = "MapActivity"
    }

    private var mapView: MapView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)

        MapLibre.getInstance(this) // init du SDK natif (aucune clé requise)

        val mv = MapView(this)
        mapView = mv
        setContentView(
            mv,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        )
        mv.onCreate(savedInstanceState)

        val pointsJson = intent.getStringExtra(EXTRA_POINTS)

        mv.getMapAsync { map ->
            val styleJson = try {
                loadAsset("osm-style.json")
            } catch (e: Exception) {
                LogFile.log(TAG, "style illisible: ${e.message}")
                return@getMapAsync
            }
            map.setStyle(Style.Builder().fromJson(styleJson)) { _ ->
                val all = mutableListOf<LatLng>()
                try {
                    val arr = JSONArray(pointsJson ?: "[]")
                    for (i in 0 until arr.length()) {
                        val f = arr.getJSONObject(i)
                        val c = f.getJSONObject("geometry").getJSONArray("coordinates")
                        val lon = c.getDouble(0)
                        val lat = c.getDouble(1)
                        val ll = LatLng(lat, lon)
                        all.add(ll)

                        val p = f.optJSONObject("properties")
                        val title = p?.optString("timestamp", "?") ?: "?"
                        val snippet = StringBuilder()
                        if (p != null) {
                            val acc = p.optDouble("accuracy_m", Double.NaN)
                            if (!acc.isNaN()) {
                                snippet.append(String.format(Locale.US, "±%.0f m", acc))
                            }
                            if (p.has("provider")) {
                                snippet.append(" (").append(p.optString("provider")).append(")")
                            }
                        }
                        map.addMarker(MarkerOptions().position(ll).title(title).snippet(snippet.toString()))

                        // Cercle de certitude (accuracy en mètres), anneau fermé, opacité modérée.
                        // Dessiné seulement s'il reste lisible (≤ 1 km) ; au-delà, la précision
                        // n'est indiquée que dans le snippet du marqueur.
                        if (p != null) {
                            val acc = p.optDouble("accuracy_m", Double.NaN)
                            if (!acc.isNaN() && acc <= 1000) {
                                map.addPolygon(
                                    PolygonOptions()
                                        .addAll(circlePoints(ll, acc))
                                        .fillColor(0x2633AAFF)
                                        .strokeColor(0x9933AAFF.toInt())
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    LogFile.log(TAG, "affichage points erreur: ${e.message}")
                }
                if (all.isNotEmpty()) {
                    map.moveCamera(CameraUpdateFactory.newLatLngZoom(all[0], 15.0))
                }
            }
        }
    }

    /** Cercle de rayon radiusM autour de center, rendu en polygone (48 sommets + anneau fermé). */
    private fun circlePoints(center: LatLng, radiusM: Double): List<LatLng> {
        val pts = mutableListOf<LatLng>()
        val n = 48
        val lat0 = Math.toRadians(center.latitude)
        val lon0 = Math.toRadians(center.longitude)
        val dr = radiusM / 6371000.0 // rayon terrestre moyen en mètres
        for (i in 0 until n) {
            val brng = 2 * Math.PI * i / n
            val lat = Math.asin(
                Math.sin(lat0) * Math.cos(dr) +
                    Math.cos(lat0) * Math.sin(dr) * Math.cos(brng)
            )
            val lon = lon0 + Math.atan2(
                Math.sin(brng) * Math.sin(dr) * Math.cos(lat0),
                Math.cos(dr) - Math.sin(lat0) * Math.sin(lat)
            )
            pts.add(LatLng(Math.toDegrees(lat), Math.toDegrees(lon)))
        }
        pts.add(pts[0]) // anneau fermé explicitement
        return pts
    }

    private fun loadAsset(name: String): String {
        assets.open(name).use { input ->
            return String(input.readBytes(), Charsets.UTF_8)
        }
    }

    override fun onStart() {
        super.onStart()
        mapView?.onStart()
    }

    override fun onResume() {
        super.onResume()
        mapView?.onResume()
    }

    override fun onPause() {
        super.onPause()
        mapView?.onPause()
    }

    override fun onStop() {
        super.onStop()
        mapView?.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        mapView?.onDestroy()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView?.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView?.onSaveInstanceState(outState)
    }
}
