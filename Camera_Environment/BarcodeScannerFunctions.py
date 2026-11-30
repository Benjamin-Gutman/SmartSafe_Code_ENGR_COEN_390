import cv2
import time
from picamera2 import Picamera2
from pyzbar.pyzbar import decode
from libcamera import controls
import numpy as np
from Database_Files.Schemas.Inventory import Inventory

class InventoryPositionReturn(Inventory):
    center: tuple[int,int]

def camera_init() -> Picamera2:
    picam2 = Picamera2()
    picam2.configure(picam2.create_preview_configuration(main = {"size": (1920, 1080),"format":"RGB888"}))
    picam2.start()
    picam2.set_controls({"AfMode": controls.AfModeEnum.Continuous})
    time.sleep(1.5)
    if "AfMode" in picam2.camera_controls:
        picam2.autofocus_cycle()
    return picam2


def get_frame(picam2: Picamera2) -> np.ndarray:
    return picam2.capture_array()


def process_frame(frame: np.ndarray) -> np.ndarray:
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)  
    clahe = cv2.createCLAHE( clipLimit=2.0,tileGridSize=(8,8))
    enhanced = clahe.apply(gray)
    threshold = cv2.adaptiveThreshold(enhanced,255,cv2.ADAPTIVE_THRESH_GAUSSIAN_C,cv2.THRESH_BINARY,31,5)
    return frame

def get_barcodes(processed_frame: np.ndarray) -> list[Inventory]:
    results: list[InventoryPositionReturn] = []
    for barcode in decode(processed_frame):
        x,y,w,h = barcode.rect
        center = (x+w//2, y+h//2)
        results.append(InventoryPositionReturn(item_barcode = barcode.data.decode("utf-8"), quantity =1, center = center))
    return results
