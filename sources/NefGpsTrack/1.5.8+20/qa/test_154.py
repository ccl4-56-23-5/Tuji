import unittest, tempfile, os, sys
from pathlib import Path
from dataclasses import replace, asdict
from unittest.mock import Mock, patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'windows'))
import batch, library, clp_codec as codec, operations, time_match

class Review(unittest.TestCase):
    def setUp(self):
        tmp=tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name)
        self.photo=self.root/'photos'/'sample.jpg'
        self.photo.parent.mkdir()
        self.photo.write_bytes(b'initial')
        self.track=self.root/'route.clp'
        self.track.touch()
        self.options=batch.Options((self.track,),None,(self.photo,),self.root/'backup','+00:00',0,in_place=True)
        self.point=codec.TrackPoint(1700000000000,30,105,None,4,None,None,'gps')
        row=batch.PlanRow(self.photo,Path(self.photo.name),7,self.photo.stat().st_mtime_ns,self.point.t,'+00:00',
            time_match.Match(self.point,'exact',0,self.point.t,None),'ready','',1,digest=batch.fingerprint(self.photo))
        self.plan=batch.Plan(self.options,1,(row,))
        self.exif=Mock()
        self.exif.metadata.return_value={'File:FileType':'JPEG'}
        self.exif.has_existing_position.return_value=False
        self.exif.write_gps.side_effect=lambda path,p:path.write_bytes(b'changed')

    def test_concurrent_save(self):
        def edit(path,p):
            self.photo.write_bytes(b'editing')
            os.utime(self.photo,ns=(self.plan.rows[0].mtime_ns,)*2)
        self.exif.verify_gps.side_effect=edit
        plan=replace(self.plan,options=replace(self.options,output=None))
        self.assertEqual(batch.execute_plan(plan,self.exif)[0].result,'error')
        self.assertEqual(self.photo.read_bytes(),b'editing')

    def test_restore_guards(self):
        undo=[]
        self.assertEqual(batch.execute_plan(self.plan,self.exif,undo=undo)[0].result,'written')
        self.photo.write_bytes(b'new edit')
        self.assertEqual(operations.restore(undo)['skipped'],1)
        self.assertEqual(self.photo.read_bytes(),b'new edit')
        self.photo.write_bytes(b'changed')
        self.assertEqual(operations.restore(undo)['restored'],1)
        self.assertEqual(self.photo.read_bytes(),b'initial')

    def test_gaps(self):
        for seconds in (120,121,600,601,36000):
            start=self.point.t
            end=start+seconds*1000
            index=time_match.build_track_index([self.point,replace(self.point,t=end,lat=31)])
            match=time_match.match_track(index,(start+end)//2)
            source=batch.TrackSource(self.track,'test',index)
            for policy,limit in [('strict',120),('medium',600),('all',36000)]:
                options=replace(self.options,gap_policy=policy)
                self.assertEqual(batch.review_gap(source,match,options)[1],seconds>limit)
                split=replace(source,segments=((start,start),(end,end)))
                self.assertTrue(batch.review_gap(split,match,options)[1])
                self.assertEqual(batch.review_gap(split,match,replace(options,bridge=True))[1],seconds>limit)

    def test_adjust(self):
        adjusted=batch.manual_plan(self.plan,[1],-33,150)
        self.assertEqual(adjusted.rows[0].match.point.lat,-33)
        self.assertIsNone(adjusted.rows[0].match.point.alt)
        with self.assertRaises(ValueError):batch.manual_plan(self.plan,[1],100,0)

    def test_clock(self):
        self.exif.metadata.return_value={'ExifIFD:DateTimeOriginal':'2026:02:03 07:59:58','GPS:GPSDateStamp':'2026:02:03','GPS:GPSTimeStamp':'00:00:01'}
        self.assertEqual(operations.recommend_clock([self.photo],self.exif,'+08:00')['seconds'],3)

    def test_clock_midnight_and_zone(self):
        stamp,_=time_match.capture_utc_ms({'ExifIFD:DateTimeOriginal':'2026:12:01 23:59:58'},'+08:00',0)
        self.assertEqual(operations.align_clock(stamp,'2026-12-02T00:00:03.100','+08:00'),5.1)
        self.assertEqual(operations.align_clock(stamp,'2026-12-01T15:59:57','+00:00'),-1)

    def test_supported_motion(self):
        opts=replace(self.options,gap_policy='adaptive')
        for span,expected in [(30,False),(180,False),(300,False),(301,True)]:
            times=[0,10,10+span,20+span]
            rows=[replace(self.point,t=t*1000,speed=1.5,lat=1.5*t/111195.08) for t in times]
            index=time_match.build_track_index(rows)
            source=batch.TrackSource(self.track,'gap',index)
            match=time_match.match_track(index,10000+500*span)
            self.assertEqual(batch.review_gap(source,match,opts)[1],expected)
            self.assertAlmostEqual(match.point.lat*111195.08,1.5*(10+span/2),places=4)
            self.assertIsNone(match.point.alt)
            broken=rows[:2]+[replace(p,lat=p.lat+1) for p in rows[2:]]
            idx=time_match.build_track_index(broken)
            self.assertTrue(batch.review_gap(replace(source,index=idx),time_match.match_track(idx,10000+500*span),opts)[1])

    def test_burst_rejection(self):
        from route_benchmark import synthetic
        import smoothing
        rows,truth=synthetic('burst',104)
        fitted=smoothing._fit(rows)
        self.assertLess(max(abs(fitted[i][0])*111195.08 for i in range(18,23)),12)
        self.assertGreater(rows[20]['lat']*111195.08,150)

    def test_password_rotation(self):
        lib=library.Library(self.root/'library')
        lib.set_password('unit-test-first')
        payload=dict(schema=codec.SCHEMA,points=[asdict(self.point)],createdUtcMs=self.point.t,mode='single')
        blob=codec.encrypt_clp(payload,'unit-test-first')
        with patch.object(codec,'_key',wraps=codec._key) as key:
            lib._decode(blob)
            self.assertEqual(key.call_count,1)
        name=lib.import_bytes('one.clp',blob)
        lib.set_password('unit-test-second')
        self.assertEqual(lib.list()[0]['count'],1)
        self.assertNotIn(b'unit-test',lib.vault.read_bytes())
        fresh=library.Library(lib.root)
        with patch.object(fresh,'load',side_effect=AssertionError('index missed')):
            self.assertEqual(fresh.list()[0]['count'],1)
        self.assertEqual(fresh.load(fresh.path(name))['mode'],'single')
        fresh.set_password(None)
        self.assertEqual(fresh.list()[0]['state'],'error')
        self.assertTrue(fresh.path(name).exists())

if __name__=='__main__':
    unittest.main(verbosity=2)
