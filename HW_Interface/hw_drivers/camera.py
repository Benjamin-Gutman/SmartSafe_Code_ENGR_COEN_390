import logging 
import threading
import time
from Camera_Environment.BarcodeScannerFunctions import InventoryPositionReturn
from Database_Files.Schemas.Inventory import Inventory

inventory_timeout = 5.0

log = logging.getLogger("hw")

class Camera:
    def __init__(self, loop):

        from Camera_Environment import BarcodeScannerFunctions

        self.loop = loop
        self._lib = BarcodeScannerFunctions
        self._camera = BarcodeScannerFunctions.camera_init()
        self._busy = False

# -- Public Functions -- #

    def scan(self, on_result):
        """ Tries to scan and calls on_result when scan completes. Returns false if scan failes (i.e. scan is already happens) """

        if self._busy:
            return False
        
        self._busy = True
        threading.Thread(target=self._work, args=(on_result,), daemon=True).start()
        return True



# -- Internal Functions -- #

    def _work(self, on_result):
        """ Functions is called in thread. Gets frame and pulls barcodes from the image. Calls _finish function when done scanning """

        same_spot_threshold = 0.05
        try:
            time.sleep(0.5)
            start = time.monotonic()
            scans = []
            while (time.monotonic()-start < inventory_timeout):
                frame = self._lib.get_frame(self._camera)
                height, width = frame.shape[:2]
                new_scans = self._lib.get_barcodes(self._lib.process_frame(frame))
                for scan in new_scans:
                    matched = False
                    for known in scans:
                        if scan.item_barcode != known.item_barcode:
                            continue
                        dx = abs(known.center[0] - scan.center[0])/width
                        dy = abs(known.center[1] - scan.center[1])/height
                        if (dx+dy)/2 <= same_spot_threshold:
                            known.center=scan.center
                            matched = True
                            break
                    if not matched:
                        scans.append(scan)

            from collections import Counter
            counts = Counter(scan.item_barcode for scan in scans)
            result = [Inventory(item_barcode=bar, quantity=qty) for bar, qty in counts.items()]
        
        except Exception:
            log.exception("scan failed")    
            result = None

        self.loop.call_from_thread(lambda: self._finish(on_result, result))

    def _finish(self, on_result, inventory):
        """ Sets busy flag to false and passes the resulting inventory in the on_result function defined externally """
        self._busy = False
        on_result(inventory)

def make_camera(loop):
       
    try:
        return Camera(loop)
    except Exception as error:
        log.warning("camera not available (%s); scanning is disabled", error)
        return None
